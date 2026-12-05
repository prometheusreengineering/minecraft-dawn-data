package ing.prometheusreengineer.minecraft.dawn.replay;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PongWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshakerFactory;
import io.netty.util.concurrent.ScheduledFuture;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One client connection to the replay: REST requests answered by {@link ReplayBackend}, and Dawn's websocket played as
 * the real one plays it: a welcome on connect, an answer to each subscription, a ping each heartbeat interval, and the
 * backend's pushes.
 */
final class ServeHandler extends SimpleChannelInboundHandler<Object> implements ReplayBackend.Session {
    private static final Logger log = LoggerFactory.getLogger(ServeHandler.class);

    private final ReplayBackend backend;
    private final AtomicInteger connections;
    private final Set<String> channels = ConcurrentHashMap.newKeySet();

    private ChannelHandlerContext ctx;
    private WebSocketServerHandshaker handshaker;
    private ScheduledFuture<?> heartbeat;
    private int conn;

    ServeHandler(ReplayBackend backend, AtomicInteger connections) {
        this.backend = backend;
        this.connections = connections;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, Object msg) {
        if (msg instanceof FullHttpRequest request) {
            if (isUpgrade(request)) {
                openWebSocket(ctx, request);
            } else {
                answer(ctx, request);
            }
        } else if (msg instanceof WebSocketFrame frame) {
            onFrame(ctx, frame);
        }
    }

    private static boolean isUpgrade(FullHttpRequest request) {
        return HttpMethod.GET.equals(request.method())
                && HttpHeaderValues.WEBSOCKET.contentEqualsIgnoreCase(request.headers().get(HttpHeaderNames.UPGRADE));
    }

    private void answer(ChannelHandlerContext ctx, FullHttpRequest request) {
        String method = request.method().name();
        String path = request.uri();
        ReplayBackend.Reply reply = backend.http(method, path, ByteBufUtil.getBytes(request.content()));
        log.info("{} {} -> {}", method, Redaction.path(path), reply.status());
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(reply.status()), Unpooled.wrappedBuffer(reply.body()));
        if (reply.contentType() != null) {
            response.headers().set(HttpHeaderNames.CONTENT_TYPE, reply.contentType());
        }
        boolean keepAlive = HttpUtil.isKeepAlive(request);
        HttpUtil.setContentLength(response, reply.body().length);
        HttpUtil.setKeepAlive(response, keepAlive);
        var written = ctx.writeAndFlush(response);
        if (!keepAlive) {
            written.addListener(ChannelFutureListener.CLOSE);
        }
    }

    // Websocket

    private void openWebSocket(ChannelHandlerContext ctx, FullHttpRequest request) {
        conn = connections.incrementAndGet();
        String path = request.uri();
        handshaker = new WebSocketServerHandshakerFactory(
                        "wss://" + request.headers().get(HttpHeaderNames.HOST) + path, null, false,
                        TlsServer.MAX_CONTENT)
                .newHandshaker(request);
        if (handshaker == null) {
            WebSocketServerHandshakerFactory.sendUnsupportedVersionResponse(ctx.channel());
            return;
        }
        this.ctx = ctx;
        handshaker.handshake(ctx.channel(), request).addListener(done -> {
            if (!done.isSuccess()) {
                log.warn("ws #{}: the handshake failed", conn, done.cause());
                ctx.close();
                return;
            }
            log.info("ws #{} {} open", conn, Redaction.path(path));
            ctx.pipeline().addBefore(ctx.name(), "ws-aggregator", new WebSocketFrameAggregator(TlsServer.MAX_CONTENT));
            backend.open(this);
            send(backend.welcome());
            long interval = backend.heartbeatMillis();
            heartbeat = ctx.executor().scheduleAtFixedRate(() -> {
                JsonObject ping = new JsonObject();
                ping.addProperty("type", "ping");
                send(ping);
            }, interval, interval, TimeUnit.MILLISECONDS);
        });
    }

    private void onFrame(ChannelHandlerContext ctx, WebSocketFrame frame) {
        if (frame instanceof TextWebSocketFrame text) {
            onMessage(text.text());
        } else if (frame instanceof PingWebSocketFrame) {
            ctx.writeAndFlush(new PongWebSocketFrame(frame.content().retain()));
        } else if (frame instanceof CloseWebSocketFrame close) {
            log.info("ws #{} closed by the client ({} {})", conn, close.statusCode(), close.reasonText());
            handshaker.close(ctx.channel(), close.retain());
        } else {
            backend.noteUnanswered("ws " + frame.getClass().getSimpleName());
        }
    }

    private void onMessage(String text) {
        JsonObject message;
        try {
            JsonElement parsed = JsonParser.parseString(text);
            message = parsed.isJsonObject() ? parsed.getAsJsonObject() : null;
        } catch (JsonParseException e) {
            message = null;
        }
        if (message == null) {
            backend.noteUnanswered("ws message that isn't a JSON object");
            return;
        }
        String type = message.has("type") ? message.get("type").getAsString() : "";
        switch (type) {
            case "subscribe" -> {
                JsonObject reply = backend.subscribe(message);
                if ("subscribed".equals(reply.has("type") ? reply.get("type").getAsString() : "")) {
                    channels.add(reply.get("channel").getAsString());
                }
                send(reply);
            }
            case "pong" -> {}
            default -> {
                if ("unsubscribe".equals(type) && message.has("channel")) {
                    channels.remove(message.get("channel").getAsString());
                }
                backend.noteUnanswered("ws " + type);
            }
        }
    }

    @Override
    public Set<String> channels() {
        return channels;
    }

    @Override
    public void send(JsonObject message) {
        ctx.channel().writeAndFlush(new TextWebSocketFrame(Recording.GSON.toJson(message)));
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        if (heartbeat != null) {
            heartbeat.cancel(false);
        }
        backend.closed(this);
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.warn("connection failed: {}", cause.toString());
        ctx.close();
    }
}
