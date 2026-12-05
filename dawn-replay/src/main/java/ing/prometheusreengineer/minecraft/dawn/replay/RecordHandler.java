package ing.prometheusreengineer.minecraft.dawn.replay;

import com.google.gson.JsonObject;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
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
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PongWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrameAggregator;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshakerFactory;
import java.io.ByteArrayOutputStream;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One client connection to the recorder: each HTTP request is sent on to the backend and its answer sent back; a
 * websocket upgrade opens the backend's websocket first, so a refusal (say, a rejected token) reaches the client with
 * the backend's status, and then relays messages both ways. Everything relayed is recorded, never with headers.
 */
final class RecordHandler extends SimpleChannelInboundHandler<Object> {
    private static final Logger log = LoggerFactory.getLogger(RecordHandler.class);

    // Not sent back to the client: hop-by-hop, and Content-Length, which is set from the body actually sent.
    private static final Set<String> NOT_RETURNED =
            Set.of("connection", "keep-alive", "transfer-encoding", "content-length", "upgrade", "trailer");

    private final Upstream upstream;
    private final RecordingWriter recording;
    private final Exercise exercise;
    private final AtomicInteger connections;

    // The websocket, once the client upgraded; all used on the channel's event loop, except where noted.
    private int conn;
    private WebSocket socket;
    private CompletableFuture<WebSocket> sending;
    private WebSocketServerHandshaker handshaker;
    private volatile boolean closed;

    RecordHandler(Upstream upstream, RecordingWriter recording, Exercise exercise, AtomicInteger connections) {
        this.upstream = upstream;
        this.recording = recording;
        this.exercise = exercise;
        this.connections = connections;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, Object msg) {
        if (msg instanceof FullHttpRequest request) {
            if (isUpgrade(request)) {
                openWebSocket(ctx, request);
            } else {
                forward(ctx, request);
            }
        } else if (msg instanceof WebSocketFrame frame) {
            onClientFrame(ctx, frame);
        }
    }

    private static boolean isUpgrade(FullHttpRequest request) {
        return HttpMethod.GET.equals(request.method())
                && HttpHeaderValues.WEBSOCKET.contentEqualsIgnoreCase(request.headers().get(HttpHeaderNames.UPGRADE));
    }

    // REST

    private void forward(ChannelHandlerContext ctx, FullHttpRequest request) {
        String method = request.method().name();
        String path = request.uri();
        byte[] body = ByteBufUtil.getBytes(request.content());
        String requestEncoding = request.headers().get(HttpHeaderNames.CONTENT_ENCODING);
        boolean keepAlive = HttpUtil.isKeepAlive(request);
        if (exercise != null) {
            exercise.onRequest(method, path, request.headers());
        }

        HttpRequest.Builder builder = HttpRequest.newBuilder(upstream.restUri(path))
                .timeout(Upstream.TIMEOUT)
                .method(
                        method,
                        body.length == 0
                                ? HttpRequest.BodyPublishers.noBody()
                                : HttpRequest.BodyPublishers.ofByteArray(body));
        for (Map.Entry<String, String> header : request.headers()) {
            if (Upstream.forwards(header.getKey(), false)) {
                builder.header(header.getKey(), header.getValue());
            }
        }
        upstream.http()
                .sendAsync(builder.build(), HttpResponse.BodyHandlers.ofByteArray())
                .whenComplete((response, error) -> {
                    JsonObject line = RecordingWriter.line("http");
                    line.addProperty("method", method);
                    line.addProperty("path", Redaction.path(path));
                    boolean login = Redaction.isLogin(path);
                    if (login) {
                        line.addProperty("redacted", true);
                    } else {
                        Bodies.put(line, "request", body, requestEncoding);
                    }
                    if (error != null) {
                        log.warn("{} {}: the backend didn't answer: {}", method, Redaction.path(path), error.toString());
                        line.addProperty("error", error.toString());
                        recording.write(line);
                        respond(ctx, keepAlive, new DefaultFullHttpResponse(
                                HttpVersion.HTTP_1_1, HttpResponseStatus.BAD_GATEWAY, Unpooled.EMPTY_BUFFER));
                        return;
                    }
                    String contentType = response.headers().firstValue("content-type").orElse(null);
                    line.addProperty("status", response.statusCode());
                    line.addProperty("contentType", contentType);
                    if (!login) {
                        Bodies.put(line, "body", response.body(),
                                response.headers().firstValue("content-encoding").orElse(null));
                    }
                    recording.write(line);
                    log.info("{} {} -> {}", method, Redaction.path(path), response.statusCode());
                    if (exercise != null) {
                        exercise.onResponse(method, path, response.statusCode(), line.get("body"));
                    }

                    FullHttpResponse reply = new DefaultFullHttpResponse(
                            HttpVersion.HTTP_1_1,
                            HttpResponseStatus.valueOf(response.statusCode()),
                            Unpooled.wrappedBuffer(response.body()));
                    for (Map.Entry<String, List<String>> header : response.headers().map().entrySet()) {
                        if (!NOT_RETURNED.contains(header.getKey().toLowerCase(Locale.ROOT))
                                && !header.getKey().startsWith(":")) {
                            reply.headers().add(header.getKey(), header.getValue());
                        }
                    }
                    respond(ctx, keepAlive, reply);
                });
    }

    private static void respond(ChannelHandlerContext ctx, boolean keepAlive, FullHttpResponse response) {
        HttpUtil.setContentLength(response, response.content().readableBytes());
        HttpUtil.setKeepAlive(response, keepAlive);
        var written = ctx.writeAndFlush(response);
        if (!keepAlive) {
            written.addListener(ChannelFutureListener.CLOSE);
        }
    }

    // Websocket

    private void openWebSocket(ChannelHandlerContext ctx, FullHttpRequest request) {
        Channel channel = ctx.channel();
        conn = connections.incrementAndGet();
        String path = request.uri();
        // Nothing more from the client until the backend's side is open.
        channel.config().setAutoRead(false);
        request.retain();

        WebSocket.Builder builder = upstream.http().newWebSocketBuilder().connectTimeout(Upstream.TIMEOUT);
        for (Map.Entry<String, String> header : request.headers()) {
            if (Upstream.forwards(header.getKey(), true)) {
                try {
                    builder.header(header.getKey(), header.getValue());
                } catch (IllegalArgumentException e) {
                    log.debug("ws #{}: not forwarding header {}: {}", conn, header.getKey(), e.getMessage());
                }
            }
        }
        String protocols = request.headers().get(HttpHeaderNames.SEC_WEBSOCKET_PROTOCOL);
        if (protocols != null && !protocols.isBlank()) {
            String[] each = protocols.split("\\s*,\\s*");
            builder.subprotocols(each[0], java.util.Arrays.copyOfRange(each, 1, each.length));
        }
        builder.buildAsync(upstream.wsUri(path), new BackendListener(channel))
                .whenComplete((ws, error) -> channel.eventLoop().execute(() -> {
                    try {
                        finishOpen(ctx, request, path, ws, error);
                    } finally {
                        request.release();
                    }
                }));
    }

    private void finishOpen(ChannelHandlerContext ctx, FullHttpRequest request, String path, WebSocket ws,
            Throwable error) {
        Channel channel = ctx.channel();
        JsonObject line = RecordingWriter.line("ws-open");
        line.addProperty("conn", conn);
        line.addProperty("path", Redaction.path(path));
        if (error != null) {
            Throwable cause = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
            int status = cause instanceof WebSocketHandshakeException refused
                    ? refused.getResponse().statusCode()
                    : HttpResponseStatus.BAD_GATEWAY.code();
            log.warn("ws #{} {}: the backend refused ({}): {}", conn, Redaction.path(path), status, cause.toString());
            line.addProperty("status", status);
            if (!(cause instanceof WebSocketHandshakeException)) {
                line.addProperty("error", cause.toString());
            }
            recording.write(line);
            respond(ctx, false, new DefaultFullHttpResponse(
                    HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(status), Unpooled.EMPTY_BUFFER));
            return;
        }
        if (!channel.isActive()) {
            ws.abort();
            return;
        }
        String subprotocol = ws.getSubprotocol().isEmpty() ? null : ws.getSubprotocol();
        WebSocketServerHandshaker shaker = new WebSocketServerHandshakerFactory(
                        "wss://" + request.headers().get(HttpHeaderNames.HOST) + path,
                        subprotocol,
                        false,
                        TlsServer.MAX_CONTENT)
                .newHandshaker(request);
        if (shaker == null) {
            ws.abort();
            WebSocketServerHandshakerFactory.sendUnsupportedVersionResponse(channel);
            return;
        }
        socket = ws;
        sending = CompletableFuture.completedFuture(ws);
        handshaker = shaker;
        shaker.handshake(channel, request).addListener(done -> {
            if (!done.isSuccess()) {
                log.warn("ws #{}: the client's handshake failed", conn, done.cause());
                ws.abort();
                channel.close();
                return;
            }
            line.addProperty("status", 101);
            recording.write(line);
            log.info("ws #{} {} open", conn, Redaction.path(path));
            channel.pipeline().addBefore(ctx.name(), "ws-aggregator", new WebSocketFrameAggregator(TlsServer.MAX_CONTENT));
            ws.request(1);
            channel.config().setAutoRead(true);
        });
    }

    private void onClientFrame(ChannelHandlerContext ctx, WebSocketFrame frame) {
        if (frame instanceof TextWebSocketFrame text) {
            String message = text.text();
            recordMessage("client", message.getBytes(StandardCharsets.UTF_8));
            send(ctx, ws -> ws.sendText(message, true));
        } else if (frame instanceof BinaryWebSocketFrame binary) {
            byte[] message = ByteBufUtil.getBytes(binary.content());
            recordMessage("client", message);
            send(ctx, ws -> ws.sendBinary(ByteBuffer.wrap(message), true));
        } else if (frame instanceof PingWebSocketFrame) {
            ctx.writeAndFlush(new PongWebSocketFrame(frame.content().retain()));
        } else if (frame instanceof CloseWebSocketFrame close) {
            int code = close.statusCode() < 0 ? WebSocket.NORMAL_CLOSURE : close.statusCode();
            String reason = close.reasonText();
            recordClose("client", code, reason);
            send(ctx, ws -> ws.sendClose(code, reason));
            handshaker.close(ctx.channel(), close.retain());
        }
    }

    // The JDK's WebSocket takes one send at a time.
    private void send(ChannelHandlerContext ctx, Function<WebSocket, CompletableFuture<WebSocket>> operation) {
        sending = sending.thenCompose(operation);
        sending.whenComplete((ws, error) -> {
            if (error != null) {
                log.warn("ws #{}: sending to the backend failed: {}", conn, error.toString());
                ctx.close();
            }
        });
    }

    private void recordMessage(String from, byte[] message) {
        JsonObject line = RecordingWriter.line("ws");
        line.addProperty("conn", conn);
        line.addProperty("from", from);
        Bodies.put(line, "message", message, null);
        recording.write(line);
    }

    private void recordClose(String by, int code, String reason) {
        if (closed) {
            return;
        }
        closed = true;
        JsonObject line = RecordingWriter.line("ws-close");
        line.addProperty("conn", conn);
        line.addProperty("by", by);
        line.addProperty("code", code);
        line.addProperty("reason", Redaction.text(reason == null ? "" : reason));
        recording.write(line);
        log.info("ws #{} closed by {} ({} {})", conn, by, code, reason);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        if (socket != null) {
            recordClose("client", 1006, "connection lost");
            socket.abort();
        }
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        log.warn("connection failed: {}", cause.toString());
        ctx.close();
    }

    /** The backend's side of a websocket. Called on the HttpClient's threads; Netty's writes are thread-safe. */
    private final class BackendListener implements WebSocket.Listener {
        private final Channel channel;
        private final StringBuilder text = new StringBuilder();
        private final ByteArrayOutputStream binary = new ByteArrayOutputStream();

        BackendListener(Channel channel) {
            this.channel = channel;
        }

        @Override
        public void onOpen(WebSocket ws) {
            // No request(1) yet: messages wait until the client's side is open too (finishOpen).
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            text.append(data);
            if (last) {
                String message = text.toString();
                text.setLength(0);
                recordMessage("server", message.getBytes(StandardCharsets.UTF_8));
                channel.writeAndFlush(new TextWebSocketFrame(message));
                if (exercise != null) {
                    exercise.onServerMessage(Bodies.json(message));
                }
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
            byte[] chunk = new byte[data.remaining()];
            data.get(chunk);
            binary.writeBytes(chunk);
            if (last) {
                byte[] message = binary.toByteArray();
                binary.reset();
                recordMessage("server", message);
                channel.writeAndFlush(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(message)));
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            recordClose("server", code, reason);
            channel.writeAndFlush(new CloseWebSocketFrame(code, reason)).addListener(ChannelFutureListener.CLOSE);
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            log.warn("ws #{}: the backend's side failed: {}", conn, error.toString());
            recordClose("error", 1011, error.toString());
            channel.close();
        }
    }
}
