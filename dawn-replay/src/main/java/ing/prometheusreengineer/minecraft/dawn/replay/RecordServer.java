package ing.prometheusreengineer.minecraft.dawn.replay;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.ssl.SslContext;
import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * api.dawn.gg on loopback, passing everything through to the real backend and recording it: REST calls (from the
 * patch's proxy, whose upstream is api.dawn.gg) and Dawn's websocket, on one port as the real host has them.
 */
final class RecordServer implements AutoCloseable {
    static final int MAX_CONTENT = 32 * 1024 * 1024;

    private final EventLoopGroup boss = new NioEventLoopGroup(1);
    private final EventLoopGroup workers = new NioEventLoopGroup();
    private final Channel channel;

    private RecordServer(InetSocketAddress bind, SslContext ssl, Upstream upstream, RecordingWriter recording)
            throws InterruptedException {
        AtomicInteger connections = new AtomicInteger();
        channel = new ServerBootstrap()
                .group(boss, workers)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline()
                                .addLast("tls", ssl.newHandler(ch.alloc()))
                                .addLast("http", new HttpServerCodec())
                                .addLast("aggregator", new HttpObjectAggregator(MAX_CONTENT))
                                .addLast("record", new RecordHandler(upstream, recording, connections));
                    }
                })
                .bind(bind)
                .sync()
                .channel();
    }

    static RecordServer start(InetSocketAddress bind, SslContext ssl, Upstream upstream, RecordingWriter recording)
            throws InterruptedException {
        return new RecordServer(bind, ssl, upstream, recording);
    }

    int port() {
        return ((InetSocketAddress) channel.localAddress()).getPort();
    }

    @Override
    public void close() {
        channel.close().syncUninterruptibly();
        // No quiet period: the server is closed, so nothing new can arrive.
        boss.shutdownGracefully(0, 5, TimeUnit.SECONDS);
        workers.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
    }
}
