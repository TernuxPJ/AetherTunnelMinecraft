package com.vlessws.paper;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.timeout.IdleStateHandler;

import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class StandaloneWsServer {

    private final VlessWsPlugin plugin;
    private final int port;
    private final ChannelGroup activeChannels;

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private Channel serverChannel;

    public StandaloneWsServer(VlessWsPlugin plugin, int port, ChannelGroup activeChannels) {
        this.plugin = plugin;
        this.port = port;
        this.activeChannels = activeChannels;
    }

    public boolean start() {
        this.bossGroup = new NioEventLoopGroup(1, new NamedDaemonThreadFactory("VlessWS-Boss"));
        this.workerGroup = new NioEventLoopGroup(2, new NamedDaemonThreadFactory("VlessWS-Worker"));

        try {
            ServerBootstrap bootstrap = new ServerBootstrap();
            bootstrap.group(bossGroup, workerGroup)
                    .channel(NioServerSocketChannel.class)
                    .option(ChannelOption.SO_BACKLOG, 128)
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childOption(ChannelOption.SO_KEEPALIVE, true)
                    .childOption(ChannelOption.WRITE_BUFFER_HIGH_WATER_MARK, 64 * 1024)
                    .childOption(ChannelOption.WRITE_BUFFER_LOW_WATER_MARK, 32 * 1024)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ConfigManager cfg = plugin.getConfigManager();
                            ChannelPipeline pipeline = ch.pipeline();
                            pipeline.addLast("idle-state", new IdleStateHandler(0, 0, 300));
                            pipeline.addLast("http-codec", new HttpServerCodec());
                            pipeline.addLast("http-aggregator", new HttpObjectAggregator(65536));
                            pipeline.addLast("web-panel-router", new WebPanelHandler(plugin));
                            pipeline.addLast("ws-protocol", new WebSocketServerProtocolHandler(cfg.getPath(), null, false, 65536));
                            pipeline.addLast("vless-handler", new VlessWebSocketHandler(cfg, activeChannels));
                        }
                    });

            this.serverChannel = bootstrap.bind(port).sync().channel();
            return true;
        } catch (Throwable t) {
            plugin.getLogger().warning("Standalone WebSocket server failed to bind port " + port + ": " + t.getMessage());
            stop();
            return false;
        }
    }

    public void stop() {
        if (serverChannel != null) {
            try {
                serverChannel.close().awaitUninterruptibly(2000L);
            } catch (Exception ignored) {
            }
            serverChannel = null;
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).awaitUninterruptibly(2000L);
            bossGroup = null;
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).awaitUninterruptibly(2000L);
            workerGroup = null;
        }
    }

    private static final class NamedDaemonThreadFactory implements ThreadFactory {
        private final String prefix;
        private final AtomicInteger counter = new AtomicInteger(1);

        private NamedDaemonThreadFactory(String prefix) {
            this.prefix = prefix;
        }

        @Override
        public Thread newThread(Runnable r) {
            Thread thread = new Thread(r, prefix + "-" + counter.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        }
    }
}
