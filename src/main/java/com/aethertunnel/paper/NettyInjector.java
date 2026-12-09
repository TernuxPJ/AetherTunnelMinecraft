package com.aethertunnel.paper;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.group.ChannelGroup;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.timeout.IdleStateHandler;
import org.bukkit.Bukkit;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

public class NettyInjector {

    private static final String SERVER_HOOK_NAME = "aether_server_hook";
    private static final String CHILD_INIT_NAME = "aether_child_init";
    private static final String SNIFFER_NAME = "aether_protocol_sniffer";

    private final AetherTunnelPlugin plugin;
    private final ChannelGroup activeChannels;
    private final List<Channel> hookedServerChannels = new ArrayList<Channel>();

    public NettyInjector(AetherTunnelPlugin plugin, ChannelGroup activeChannels) {
        this.plugin = plugin;
        this.activeChannels = activeChannels;
    }

    @SuppressWarnings("unchecked")
    public boolean inject() {
        try {
            Object craftServer = Bukkit.getServer();
            Method getServerMethod = craftServer.getClass().getMethod("getServer");
            Object minecraftServer = getServerMethod.invoke(craftServer);
            if (minecraftServer == null) {
                plugin.getLogger().severe("Could not obtain MinecraftServer instance.");
                return false;
            }

            Object serverConnection = resolveServerConnection(minecraftServer);
            if (serverConnection == null) {
                plugin.getLogger().severe("Could not locate NMS ServerConnection / ServerConnectionListener.");
                return false;
            }

            List<ChannelFuture> channelFutures = findChannelFutureList(serverConnection);
            if (channelFutures == null || channelFutures.isEmpty()) {
                plugin.getLogger().severe("No active Netty ChannelFuture instances found in ServerConnection.");
                return false;
            }

            ServerChannelAcceptorHook hook = new ServerChannelAcceptorHook(plugin, activeChannels);
            int injectedCount = 0;

            synchronized (channelFutures) {
                for (ChannelFuture future : channelFutures) {
                    if (future == null) {
                        continue;
                    }
                    Channel serverChannel = future.channel();
                    if (serverChannel == null || !serverChannel.isOpen()) {
                        continue;
                    }
                    ChannelPipeline pipeline = serverChannel.pipeline();
                    if (pipeline.get(SERVER_HOOK_NAME) != null) {
                        pipeline.remove(SERVER_HOOK_NAME);
                    }
                    pipeline.addFirst(SERVER_HOOK_NAME, hook);
                    hookedServerChannels.add(serverChannel);
                    injectedCount++;
                }
            }

            if (injectedCount == 0) {
                plugin.getLogger().severe("Found ServerConnection futures, but none had an open server Channel.");
                return false;
            }

            plugin.getLogger().info("Hooked " + injectedCount + " Minecraft Netty server channel(s) cleanly.");
            return true;
        } catch (Exception e) {
            plugin.getLogger().severe("Failed to inject Netty sniffer into ServerConnection: " + e.getMessage());
            return false;
        }
    }

    public void detach() {
        for (Channel serverChannel : hookedServerChannels) {
            if (serverChannel == null) {
                continue;
            }
            try {
                ChannelPipeline pipeline = serverChannel.pipeline();
                if (pipeline.get(SERVER_HOOK_NAME) != null) {
                    pipeline.remove(SERVER_HOOK_NAME);
                }
            } catch (Exception ignored) {
            }
        }
        hookedServerChannels.clear();
    }

    private Object resolveServerConnection(Object minecraftServer) throws Exception {
        String[] methodNames = new String[]{"getServerConnection", "getConnection", "ag", "ah", "ad", "ae"};
        Class<?> mcServerClass = minecraftServer.getClass();
        while (mcServerClass != null && mcServerClass != Object.class) {
            for (String mName : methodNames) {
                try {
                    Method method = mcServerClass.getDeclaredMethod(mName);
                    if (method.getParameterTypes().length == 0) {
                        method.setAccessible(true);
                        Object result = method.invoke(minecraftServer);
                        if (result != null && findChannelFutureList(result) != null) {
                            return result;
                        }
                    }
                } catch (Exception ignored) {
                }
            }

            for (Field field : mcServerClass.getDeclaredFields()) {
                String typeName = field.getType().getSimpleName();
                if ("ServerConnection".equals(typeName) || "ServerConnectionListener".equals(typeName)) {
                    try {
                        field.setAccessible(true);
                        Object value = field.get(minecraftServer);
                        if (value != null && findChannelFutureList(value) != null) {
                            return value;
                        }
                    } catch (Exception ignored) {
                    }
                }
            }

            // Deep fallback: scan any non-JDK field on MinecraftServer that holds a List<ChannelFuture>
            for (Field field : mcServerClass.getDeclaredFields()) {
                Class<?> fType = field.getType();
                if (fType.isPrimitive() || fType.getName().startsWith("java.")) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(minecraftServer);
                    if (value != null && findChannelFutureList(value) != null) {
                        return value;
                    }
                } catch (Exception ignored) {
                }
            }
            mcServerClass = mcServerClass.getSuperclass();
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private List<ChannelFuture> findChannelFutureList(Object serverConnection) throws IllegalAccessException {
        Class<?> scClass = serverConnection.getClass();
        while (scClass != null && scClass != Object.class) {
            for (Field field : scClass.getDeclaredFields()) {
                if (!List.class.isAssignableFrom(field.getType())) {
                    continue;
                }
                field.setAccessible(true);
                Object value = field.get(serverConnection);
                if (!(value instanceof List)) {
                    continue;
                }
                List<?> list = (List<?>) value;
                synchronized (list) {
                    if (!list.isEmpty() && list.get(0) instanceof ChannelFuture) {
                        return (List<ChannelFuture>) list;
                    }
                }
            }
            scClass = scClass.getSuperclass();
        }
        return null;
    }

    @ChannelHandler.Sharable
    private static final class ServerChannelAcceptorHook extends ChannelInboundHandlerAdapter {

        private final AetherTunnelPlugin plugin;
        private final ChannelGroup activeChannels;

        private ServerChannelAcceptorHook(AetherTunnelPlugin plugin, ChannelGroup activeChannels) {
            this.plugin = plugin;
            this.activeChannels = activeChannels;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            if (msg instanceof Channel) {
                final Channel child = (Channel) msg;
                child.pipeline().addFirst(CHILD_INIT_NAME, new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(final Channel ch) {
                        // Add sniffer immediately, and ensure it stays at the head after Paper/ViaVersion/ProtocolLib init
                        final ProtocolSnifferDecoder sniffer = new ProtocolSnifferDecoder(plugin, activeChannels);
                        ch.pipeline().addFirst(SNIFFER_NAME, sniffer);
                        ch.eventLoop().execute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    ChannelPipeline p = ch.pipeline();
                                    if (p.get(SNIFFER_NAME) != null && !SNIFFER_NAME.equals(p.names().get(0))) {
                                        p.remove(SNIFFER_NAME);
                                        p.addFirst(SNIFFER_NAME, sniffer);
                                    }
                                } catch (Exception ignored) {
                                }
                            }
                        });
                    }
                });
            }
            ctx.fireChannelRead(msg);
        }
    }

    private static final class ProtocolSnifferDecoder extends ByteToMessageDecoder {

        private final AetherTunnelPlugin plugin;
        private final ChannelGroup activeChannels;

        private ProtocolSnifferDecoder(AetherTunnelPlugin plugin, ChannelGroup activeChannels) {
            this.plugin = plugin;
            this.activeChannels = activeChannels;
        }

        @Override
        protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
            int readable = in.readableBytes();
            if (readable < 1) {
                return;
            }

            int idx = in.readerIndex();
            byte b0 = in.getByte(idx);

            // 1. Check Telegram SOCKS5 Proxy greeting (0x05 <nmethods 1..4> <methods...>)
            if (b0 == 0x05 && plugin.getConfigManager().isTelegramProxyEnabled()) {
                if (readable < 3) {
                    return;
                }
                int nMethods = in.getUnsignedByte(idx + 1);
                if (nMethods >= 1 && nMethods <= 4) {
                    if (readable < 2 + nMethods) {
                        return;
                    }
                    boolean validMethods = true;
                    for (int i = 0; i < nMethods; i++) {
                        int m = in.getUnsignedByte(idx + 2 + i);
                        if (m != 0x00 && m != 0x01 && m != 0x02) {
                            validMethods = false;
                            break;
                        }
                    }
                    if (validMethods) {
                        switchToTelegramSocks5Pipeline(ctx);
                        return;
                    }
                }
                ctx.pipeline().remove(this);
                return;
            }

            // 2. Fast-path: immediately pass through non-HTTP packets (Minecraft handshakes & legacy pings)
            if (b0 != 'G' && b0 != 'P' && b0 != 'H' && b0 != 'O') {
                ctx.pipeline().remove(this);
                return;
            }

            if (readable < 4) {
                return;
            }

            byte b1 = in.getByte(idx + 1);
            byte b2 = in.getByte(idx + 2);
            byte b3 = in.getByte(idx + 3);

            boolean isHttp = (b0 == 'G' && b1 == 'E' && b2 == 'T' && b3 == ' ')
                    || (b0 == 'P' && b1 == 'O' && b2 == 'S' && b3 == 'T')
                    || (b0 == 'H' && b1 == 'E' && b2 == 'A' && b3 == 'D')
                    || (b0 == 'O' && b1 == 'P' && b2 == 'T' && b3 == 'I');

            if (isHttp) {
                switchToWebSocketPipeline(ctx);
            } else {
                ctx.pipeline().remove(this);
            }
        }

        private void clearPipelineExceptSelf(ChannelHandlerContext ctx) {
            ChannelPipeline pipeline = ctx.pipeline();
            String selfName = ctx.name();
            for (String name : new ArrayList<String>(pipeline.names())) {
                if (!name.equals(selfName) && pipeline.get(name) != null) {
                    try {
                        pipeline.remove(name);
                    } catch (Exception ignored) {
                    }
                }
            }
        }

        private void switchToWebSocketPipeline(ChannelHandlerContext ctx) {
            clearPipelineExceptSelf(ctx);
            ChannelPipeline pipeline = ctx.pipeline();
            ConfigManager cfg = plugin.getConfigManager();
            pipeline.addLast("aether-idle", new IdleStateHandler(0, 0, 300));
            pipeline.addLast("aether-http-codec", new HttpServerCodec());
            pipeline.addLast("aether-http-agg", new HttpObjectAggregator(65536));
            pipeline.addLast("aether-web-router", new WebPanelHandler(plugin));
            pipeline.addLast("aether-ws-proto", new WebSocketServerProtocolHandler(cfg.getPath(), null, false, 65536));
            pipeline.addLast("aether-vless", new VlessWebSocketHandler(cfg, activeChannels));
            pipeline.remove(this);
        }

        private void switchToTelegramSocks5Pipeline(ChannelHandlerContext ctx) {
            clearPipelineExceptSelf(ctx);
            ChannelPipeline pipeline = ctx.pipeline();
            pipeline.addLast("aether-idle", new IdleStateHandler(0, 0, 300));
            pipeline.addLast("aether-tg-socks5", new TelegramSocks5Handler(plugin.getConfigManager(), activeChannels));
            pipeline.remove(this);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            plugin.getLogger().warning("[AetherTunnel] Sniffer error: " + cause.getClass().getSimpleName() + ": " + cause.getMessage());
            ctx.close();
        }
    }
}
