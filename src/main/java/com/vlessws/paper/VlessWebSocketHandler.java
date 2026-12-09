package com.vlessws.paper;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.util.AttributeKey;
import io.netty.util.ReferenceCountUtil;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Queue;

public class VlessWebSocketHandler extends SimpleChannelInboundHandler<BinaryWebSocketFrame> {

    public static final AttributeKey<String> PROXY_IP_ATTR = AttributeKey.valueOf("vless_ws_proxy_ip");

    private static final byte VLESS_VERSION = 0x00;
    private static final byte CMD_TCP = 0x01;
    private static final byte ADDR_TYPE_IPV4 = 0x01;
    private static final byte ADDR_TYPE_DOMAIN = 0x02;
    private static final byte ADDR_TYPE_IPV6 = 0x03;

    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int MAX_PENDING_BYTES = 1024 * 1024; // 1 MB cap while connecting

    private final ConfigManager configManager;
    private final ChannelGroup activeChannels;
    private final Queue<ByteBuf> pendingClientFrames = new ArrayDeque<ByteBuf>();

    private boolean headerParsed = false;
    private boolean connecting = false;
    private int pendingBytes = 0;
    private Channel outboundChannel;

    public VlessWebSocketHandler(ConfigManager configManager, ChannelGroup activeChannels) {
        this.configManager = configManager;
        this.activeChannels = activeChannels;
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt == WebSocketServerProtocolHandler.ServerHandshakeStateEvent.HANDSHAKE_COMPLETE) {
            activeChannels.add(ctx.channel());
        } else if (evt instanceof IdleStateEvent) {
            ctx.close();
            return;
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, BinaryWebSocketFrame frame) {
        ByteBuf buf = frame.content();

        if (!headerParsed) {
            parseVlessHeaderAndConnect(ctx, buf);
            return;
        }

        if (outboundChannel != null && outboundChannel.isActive()) {
            outboundChannel.writeAndFlush(buf.retain());
            if (!outboundChannel.isWritable()) {
                ctx.channel().config().setAutoRead(false);
            }
        } else if (connecting) {
            int size = buf.readableBytes();
            if (pendingBytes + size > MAX_PENDING_BYTES) {
                releasePendingFrames();
                ctx.close();
                return;
            }
            pendingClientFrames.add(buf.retain());
            pendingBytes += size;
        } else {
            ctx.close();
        }
    }

    private void parseVlessHeaderAndConnect(final ChannelHandlerContext ctx, ByteBuf buf) {
        if (buf.readableBytes() < 22) {
            ctx.close();
            return;
        }

        byte version = buf.readByte();
        if (version != VLESS_VERSION) {
            ctx.close();
            return;
        }

        byte[] clientUuid = new byte[16];
        buf.readBytes(clientUuid);
        if (!MessageDigest.isEqual(configManager.getUuidBytes(), clientUuid)) {
            ctx.close();
            return;
        }

        int addonsLength = buf.readUnsignedByte();
        if (buf.readableBytes() < addonsLength + 4) {
            ctx.close();
            return;
        }
        buf.skipBytes(addonsLength);

        byte command = buf.readByte();
        if (command != CMD_TCP) {
            ctx.close();
            return;
        }

        int targetPort = buf.readUnsignedShort();
        byte addrType = buf.readByte();
        String targetHost;

        if (addrType == ADDR_TYPE_IPV4) {
            if (buf.readableBytes() < 4) {
                ctx.close();
                return;
            }
            byte[] ipv4 = new byte[4];
            buf.readBytes(ipv4);
            try {
                targetHost = InetAddress.getByAddress(ipv4).getHostAddress();
            } catch (UnknownHostException e) {
                ctx.close();
                return;
            }
        } else if (addrType == ADDR_TYPE_DOMAIN) {
            if (buf.readableBytes() < 1) {
                ctx.close();
                return;
            }
            int domainLen = buf.readUnsignedByte();
            if (domainLen == 0 || buf.readableBytes() < domainLen) {
                ctx.close();
                return;
            }
            byte[] domainBytes = new byte[domainLen];
            buf.readBytes(domainBytes);
            targetHost = new String(domainBytes, StandardCharsets.UTF_8);
        } else if (addrType == ADDR_TYPE_IPV6) {
            if (buf.readableBytes() < 16) {
                ctx.close();
                return;
            }
            byte[] ipv6 = new byte[16];
            buf.readBytes(ipv6);
            try {
                targetHost = InetAddress.getByAddress(ipv6).getHostAddress();
            } catch (UnknownHostException e) {
                ctx.close();
                return;
            }
        } else {
            ctx.close();
            return;
        }

        headerParsed = true;
        connecting = true;
        activeChannels.add(ctx.channel());

        if (buf.isReadable()) {
            int remaining = buf.readableBytes();
            if (remaining <= MAX_PENDING_BYTES) {
                pendingClientFrames.add(buf.readSlice(remaining).retain());
                pendingBytes += remaining;
            } else {
                ctx.close();
                return;
            }
        }

        final Channel wsChannel = ctx.channel();
        wsChannel.config().setAutoRead(false);

        String overrideProxy = wsChannel.attr(PROXY_IP_ATTR).get();
        String effectiveProxyRaw = (overrideProxy != null && !overrideProxy.isEmpty())
                ? overrideProxy
                : configManager.getProxyIp();
        ProxyEndpoint proxyEndpoint = ProxyEndpoint.parse(effectiveProxyRaw, targetPort);
        ProxyEndpoint directEndpoint = new ProxyEndpoint(targetHost, targetPort);

        if (proxyEndpoint != null && configManager.isProxyIpAlways()) {
            // Try ProxyIP first, automatically falling back to direct target if ProxyIP fails
            connectOutbound(wsChannel, proxyEndpoint.host, proxyEndpoint.port, directEndpoint);
        } else {
            // Default fallback mode: try direct target first, retry via ProxyIP on connect failure
            connectOutbound(wsChannel, targetHost, targetPort, proxyEndpoint);
        }
    }

    private void connectOutbound(final Channel wsChannel, final String connectHost, final int connectPort, final ProxyEndpoint fallbackEndpoint) {
        Bootstrap bootstrap = new Bootstrap();
        bootstrap.group(wsChannel.eventLoop())
                .channel(NioSocketChannel.class)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, CONNECT_TIMEOUT_MS)
                .option(ChannelOption.TCP_NODELAY, true)
                .option(ChannelOption.SO_KEEPALIVE, true)
                .option(ChannelOption.AUTO_READ, false)
                .option(ChannelOption.WRITE_BUFFER_HIGH_WATER_MARK, 64 * 1024)
                .option(ChannelOption.WRITE_BUFFER_LOW_WATER_MARK, 32 * 1024)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline().addLast("outbound-relay", new OutboundRelayHandler(wsChannel));
                    }
                });

        bootstrap.connect(connectHost, connectPort).addListener(new ChannelFutureListener() {
            @Override
            public void operationComplete(ChannelFuture future) {
                if (!future.isSuccess()) {
                    if (future.channel() != null) {
                        future.channel().close();
                    }
                    if (fallbackEndpoint != null && wsChannel.isActive()) {
                        connectOutbound(wsChannel, fallbackEndpoint.host, fallbackEndpoint.port, null);
                        return;
                    }
                    connecting = false;
                    releasePendingFrames();
                    wsChannel.close();
                    return;
                }

                connecting = false;
                if (!wsChannel.isActive()) {
                    releasePendingFrames();
                    if (future.channel() != null) {
                        future.channel().close();
                    }
                    return;
                }

                outboundChannel = future.channel();

                // Send VLESS v0 response header [0x00, 0x00] before forwarding any target payload
                ByteBuf responseHeader = Unpooled.wrappedBuffer(new byte[]{VLESS_VERSION, 0x00});
                wsChannel.writeAndFlush(new BinaryWebSocketFrame(responseHeader));

                // Flush initial payload and any queued frames to target TCP channel
                ByteBuf queued;
                boolean wrote = false;
                while ((queued = pendingClientFrames.poll()) != null) {
                    outboundChannel.write(queued);
                    wrote = true;
                }
                pendingBytes = 0;
                if (wrote) {
                    outboundChannel.flush();
                }

                if (outboundChannel.isWritable()) {
                    wsChannel.config().setAutoRead(true);
                }
                if (wsChannel.isWritable()) {
                    outboundChannel.config().setAutoRead(true);
                }
            }
        });
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        if (ctx.channel().isWritable() && outboundChannel != null && outboundChannel.isActive()) {
            outboundChannel.config().setAutoRead(true);
        }
        super.channelWritabilityChanged(ctx);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        releasePendingFrames();
        if (outboundChannel != null) {
            closeOnFlush(outboundChannel);
            outboundChannel = null;
        }
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        releasePendingFrames();
        closeOnFlush(ctx.channel());
    }

    private void releasePendingFrames() {
        ByteBuf queued;
        while ((queued = pendingClientFrames.poll()) != null) {
            ReferenceCountUtil.release(queued);
        }
        pendingBytes = 0;
    }

    private static void closeOnFlush(Channel ch) {
        if (ch != null && ch.isActive()) {
            ch.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
        }
    }

    public static final class ProxyEndpoint {
        public final String host;
        public final int port;

        private ProxyEndpoint(String host, int port) {
            this.host = host;
            this.port = port;
        }

        public static ProxyEndpoint parse(String raw, int defaultPort) {
            if (raw == null) {
                return null;
            }
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                return null;
            }

            String host;
            int port = defaultPort;

            if (trimmed.startsWith("[")) {
                int closeBracket = trimmed.indexOf(']');
                if (closeBracket <= 1) {
                    return null;
                }
                host = trimmed.substring(1, closeBracket).trim();
                if (closeBracket + 1 < trimmed.length() && trimmed.charAt(closeBracket + 1) == ':') {
                    port = parsePort(trimmed.substring(closeBracket + 2), defaultPort);
                }
            } else {
                int firstColon = trimmed.indexOf(':');
                int lastColon = trimmed.lastIndexOf(':');
                if (firstColon > 0 && firstColon == lastColon) {
                    host = trimmed.substring(0, firstColon).trim();
                    port = parsePort(trimmed.substring(firstColon + 1), defaultPort);
                } else {
                    host = trimmed;
                }
            }

            if (host.isEmpty() || port < 1 || port > 65535) {
                return null;
            }
            return new ProxyEndpoint(host, port);
        }

        private static int parsePort(String portStr, int fallback) {
            try {
                int parsed = Integer.parseInt(portStr.trim());
                return (parsed >= 1 && parsed <= 65535) ? parsed : fallback;
            } catch (NumberFormatException e) {
                return fallback;
            }
        }
    }

    private static final class OutboundRelayHandler extends ChannelInboundHandlerAdapter {

        private final Channel wsChannel;

        private OutboundRelayHandler(Channel wsChannel) {
            this.wsChannel = wsChannel;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (!(msg instanceof ByteBuf)) {
                ReferenceCountUtil.release(msg);
                return;
            }
            ByteBuf data = (ByteBuf) msg;
            if (wsChannel.isActive()) {
                wsChannel.writeAndFlush(new BinaryWebSocketFrame(data));
                if (!wsChannel.isWritable()) {
                    ctx.channel().config().setAutoRead(false);
                }
            } else {
                ReferenceCountUtil.release(data);
                ctx.close();
            }
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
            if (ctx.channel().isWritable() && wsChannel.isActive()) {
                wsChannel.config().setAutoRead(true);
            }
            super.channelWritabilityChanged(ctx);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            closeOnFlush(wsChannel);
            super.channelInactive(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            closeOnFlush(ctx.channel());
        }
    }
}
