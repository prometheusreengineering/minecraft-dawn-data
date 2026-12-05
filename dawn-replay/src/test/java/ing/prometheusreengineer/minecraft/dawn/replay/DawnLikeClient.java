package ing.prometheusreengineer.minecraft.dawn.replay;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakeException;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshaker13;
import io.netty.handler.codec.http.websocketx.WebSocketVersion;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import java.io.File;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;

/**
 * Connects the way Dawn's client does (its ChatServerHandler, 'or' in the build this was read from): Netty to the host on
 * a port, TLS with the cipher list it asks for, checked against the host name. {@link #asDawn} also trusts what Dawn
 * trusts, the default TrustManagerFactory, and lets the JDK resolve the host; {@link #trusting} trusts a given CA and
 * connects to a given address, for tests without the agent.
 */
final class DawnLikeClient implements AutoCloseable {
    static final String HOST = "api.dawn.gg";
    private static final List<String> CIPHERS = Arrays.asList(
            "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
            "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
            "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
            "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA384",
            "TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA384",
            "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA256");

    private final SslContext ssl;
    private final String address;
    private final int port;
    private final EventLoopGroup group = new NioEventLoopGroup(1);

    private DawnLikeClient(SslContext ssl, String address, int port) {
        this.ssl = ssl;
        this.address = address;
        this.port = port;
    }

    @SuppressWarnings("deprecation")
    static DawnLikeClient asDawn(int port) throws Exception {
        return new DawnLikeClient(
                SslContext.newClientContext((File) null, (TrustManagerFactory) null, CIPHERS, null, 0L, 0L), HOST, port);
    }

    static DawnLikeClient trusting(X509Certificate ca, String address, int port) throws Exception {
        return new DawnLikeClient(SslContextBuilder.forClient().trustManager(ca).ciphers(CIPHERS).build(), address, port);
    }

    record Response(int status, String body) {}

    Response request(String method, String path, String body, Map<String, String> headers) throws Exception {
        CompletableFuture<Response> result = new CompletableFuture<>();
        Channel channel = connect(new SimpleChannelInboundHandler<FullHttpResponse>() {
            @Override
            protected void channelRead0(ChannelHandlerContext ctx, FullHttpResponse response) {
                result.complete(new Response(response.status().code(), response.content().toString(StandardCharsets.UTF_8)));
            }

            @Override
            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                result.completeExceptionally(cause);
            }
        });
        try {
            byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            FullHttpRequest request = new DefaultFullHttpRequest(
                    HttpVersion.HTTP_1_1, HttpMethod.valueOf(method), path, Unpooled.wrappedBuffer(bytes));
            request.headers().set(HttpHeaderNames.HOST, HOST);
            headers.forEach(request.headers()::set);
            if (body != null) {
                request.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
            }
            HttpUtil.setContentLength(request, bytes.length);
            channel.writeAndFlush(request);
            return result.get(20, TimeUnit.SECONDS);
        } finally {
            channel.close();
        }
    }

    /** A websocket session: messages from the server queue up in {@link #received}. */
    final class Session {
        final BlockingQueue<String> received = new LinkedBlockingQueue<>();
        final CompletableFuture<Void> open = new CompletableFuture<>();
        Channel channel;

        void send(String text) {
            channel.writeAndFlush(new TextWebSocketFrame(text));
        }

        String next() throws InterruptedException {
            String message = received.poll(20, TimeUnit.SECONDS);
            if (message == null) {
                throw new AssertionError("no message from the server");
            }
            return message;
        }

        void close() throws InterruptedException {
            channel.writeAndFlush(new CloseWebSocketFrame(1000, "bye"));
            channel.closeFuture().await(10, TimeUnit.SECONDS);
        }
    }

    /** Opens a websocket; a refused upgrade fails with the status in {@link WebSocketClientHandshakeException}. */
    Session websocket(String path, Map<String, String> headers) throws Exception {
        URI uri = new URI("wss://" + HOST + path);
        DefaultHttpHeaders extra = new DefaultHttpHeaders();
        headers.forEach(extra::add);
        WebSocketClientHandshaker handshaker =
                new WebSocketClientHandshaker13(uri, WebSocketVersion.V13, "", false, extra, 64000);
        Session session = new Session();
        session.channel = connect(new SimpleChannelInboundHandler<Object>() {
            @Override
            public void channelActive(ChannelHandlerContext ctx) {
                handshaker.handshake(ctx.channel());
            }

            @Override
            protected void channelRead0(ChannelHandlerContext ctx, Object msg) {
                if (!handshaker.isHandshakeComplete()) {
                    try {
                        handshaker.finishHandshake(ctx.channel(), (FullHttpResponse) msg);
                        session.open.complete(null);
                    } catch (RuntimeException e) {
                        session.open.completeExceptionally(e);
                    }
                } else if (msg instanceof TextWebSocketFrame frame) {
                    session.received.add(frame.text());
                }
            }

            @Override
            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                session.open.completeExceptionally(cause);
                ctx.close();
            }
        });
        session.open.get(20, TimeUnit.SECONDS);
        return session;
    }

    static int refusedStatus(Throwable error) {
        Throwable cause = error.getCause() != null ? error.getCause() : error;
        return ((WebSocketClientHandshakeException) cause).response().status().code();
    }

    private Channel connect(SimpleChannelInboundHandler<?> handler) throws InterruptedException {
        return new Bootstrap()
                .group(group)
                .channel(NioSocketChannel.class)
                .handler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        SslHandler tls = ssl.newHandler(ch.alloc(), HOST, port);
                        SSLParameters parameters = tls.engine().getSSLParameters();
                        parameters.setEndpointIdentificationAlgorithm("HTTPS");
                        tls.engine().setSSLParameters(parameters);
                        ch.pipeline().addLast(tls, new HttpClientCodec(), new HttpObjectAggregator(1 << 20), handler);
                    }
                })
                .connect(address, port)
                .sync()
                .channel();
    }

    @Override
    public void close() {
        group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
    }
}
