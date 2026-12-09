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
import io.netty.util.concurrent.ScheduledFuture;

import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Locale;
import java.util.Queue;
import java.util.concurrent.TimeUnit;

public class VlessWebSocketHandler extends SimpleChannelInboundHandler<BinaryWebSocketFrame> {

    public static final AttributeKey<String> PROXY_IP_ATTR = AttributeKey.valueOf("vless_ws_proxy_ip");

    private static final byte VLESS_VERSION = 0x00;
    private static final byte CMD_TCP = 0x01;
    private static final byte ADDR_TYPE_IPV4 = 0x01;
    private static final byte ADDR_TYPE_DOMAIN = 0x02;
    private static final byte ADDR_TYPE_IPV6 = 0x03;

    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int FIRST_BYTE_TIMEOUT_MS = 4500;
    private static final int MAX_PENDING_BYTES = 1024 * 1024; // 1 MB cap while connecting
    private static final int MAX_REPLAY_BYTES = 64 * 1024;    // 64 KB replay buffer for seamless fallback

    private final ConfigManager configManager;
    private final ChannelGroup activeChannels;
    private final Queue<ByteBuf> pendingClientFrames = new ArrayDeque<ByteBuf>();
    private final ByteArrayOutputStream replayBuffer = new ByteArrayOutputStream();

    private boolean headerParsed = false;
    private boolean connecting = false;
    private boolean vlessResponseSent = false;
    private boolean awaitingFirstResponse = false;
    private int pendingBytes = 0;

    private String targetHost;
    private int targetPort;
    private byte targetAddrType;
    private byte[] targetRawAddr;

    private Channel outboundChannel;
    private ScheduledFuture<?> firstByteTimer;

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
            if (awaitingFirstResponse) {
                appendReplayBytes(buf);
            }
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

        this.targetPort = buf.readUnsignedShort();
        this.targetAddrType = buf.readByte();

        if (targetAddrType == ADDR_TYPE_IPV4) {
            if (buf.readableBytes() < 4) {
                ctx.close();
                return;
            }
            byte[] ipv4 = new byte[4];
            buf.readBytes(ipv4);
            this.targetRawAddr = ipv4;
            try {
                this.targetHost = InetAddress.getByAddress(ipv4).getHostAddress();
            } catch (UnknownHostException e) {
                ctx.close();
                return;
            }
        } else if (targetAddrType == ADDR_TYPE_DOMAIN) {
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
            this.targetRawAddr = domainBytes;
            this.targetHost = new String(domainBytes, StandardCharsets.UTF_8);
        } else if (targetAddrType == ADDR_TYPE_IPV6) {
            if (buf.readableBytes() < 16) {
                ctx.close();
                return;
            }
            byte[] ipv6 = new byte[16];
            buf.readBytes(ipv6);
            this.targetRawAddr = ipv6;
            try {
                this.targetHost = InetAddress.getByAddress(ipv6).getHostAddress();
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
        ProxyEndpoint directEndpoint = ProxyEndpoint.direct(targetHost, targetPort);

        if (proxyEndpoint != null && configManager.isProxyIpAlways()) {
            // Always mode: try ProxyIP / SOCKS5 / HTTP proxy first, seamlessly replay to Direct if rejected or failed
            connectOutbound(wsChannel, proxyEndpoint, directEndpoint);
        } else {
            // Fallback mode: try Direct first, retry via ProxyIP / SOCKS5 / HTTP proxy on failure
            connectOutbound(wsChannel, directEndpoint, proxyEndpoint);
        }
    }

    private void connectOutbound(final Channel wsChannel, final ProxyEndpoint primary, final ProxyEndpoint fallback) {
        connecting = true;
        outboundChannel = null;
        cancelFirstByteTimer();

        final OutboundRelayHandler relayHandler = new OutboundRelayHandler(wsChannel, primary, fallback);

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
                        if (primary.type == ProxyType.SOCKS5) {
                            ch.pipeline().addLast("socks5-handshake", new Socks5HandshakeHandler(
                                    primary, targetHost, targetPort, targetAddrType, targetRawAddr,
                                    new HandshakeCallback() {
                                        @Override
                                        public void onSuccess(Channel channel, ByteBuf trailing) {
                                            onOutboundReady(wsChannel, channel, primary, fallback, relayHandler, trailing);
                                        }

                                        @Override
                                        public void onFailure(Channel channel) {
                                            handleAttemptFailure(wsChannel, channel, fallback);
                                        }
                                    }
                            ));
                        } else if (primary.type == ProxyType.HTTP) {
                            ch.pipeline().addLast("http-connect-handshake", new HttpConnectHandshakeHandler(
                                    primary, targetHost, targetPort,
                                    new HandshakeCallback() {
                                        @Override
                                        public void onSuccess(Channel channel, ByteBuf trailing) {
                                            onOutboundReady(wsChannel, channel, primary, fallback, relayHandler, trailing);
                                        }

                                        @Override
                                        public void onFailure(Channel channel) {
                                            handleAttemptFailure(wsChannel, channel, fallback);
                                        }
                                    }
                            ));
                        }
                        ch.pipeline().addLast("outbound-relay", relayHandler);
                    }
                });

        bootstrap.connect(primary.host, primary.port).addListener(new ChannelFutureListener() {
            @Override
            public void operationComplete(ChannelFuture future) {
                if (!future.isSuccess()) {
                    handleAttemptFailure(wsChannel, future.channel(), fallback);
                    return;
                }
                if (!wsChannel.isActive()) {
                    releasePendingFrames();
                    if (future.channel() != null) {
                        future.channel().close();
                    }
                    return;
                }
                if (primary.type == ProxyType.DIRECT || primary.type == ProxyType.PROXY_IP) {
                    onOutboundReady(wsChannel, future.channel(), primary, fallback, relayHandler, null);
                }
                // For SOCKS5 and HTTP, handshake handler runs on channelActive and invokes onOutboundReady
            }
        });
    }

    private void onOutboundReady(final Channel wsChannel, final Channel ch, final ProxyEndpoint primary,
                                 final ProxyEndpoint fallback, final OutboundRelayHandler relayHandler,
                                 ByteBuf trailing) {
        if (!wsChannel.isActive()) {
            ReferenceCountUtil.release(trailing);
            releasePendingFrames();
            ch.close();
            return;
        }

        connecting = false;
        outboundChannel = ch;
        relayHandler.markReady();

        // Only arm first-byte replay fallback when trying a CF ProxyIP with a fallback available
        boolean armReplay = (primary.type == ProxyType.PROXY_IP && fallback != null);
        awaitingFirstResponse = armReplay;

        if (!armReplay && !vlessResponseSent) {
            sendVlessResponseHeader(wsChannel);
        }

        boolean wrote = false;
        if (replayBuffer.size() > 0) {
            byte[] prev = replayBuffer.toByteArray();
            if (!armReplay) {
                replayBuffer.reset();
            }
            ch.write(Unpooled.wrappedBuffer(prev));
            wrote = true;
        }

        ByteBuf queued;
        while ((queued = pendingClientFrames.poll()) != null) {
            if (armReplay) {
                appendReplayBytes(queued);
            }
            ch.write(queued);
            wrote = true;
        }
        pendingBytes = 0;
        if (wrote) {
            ch.flush();
        }

        if (armReplay) {
            firstByteTimer = wsChannel.eventLoop().schedule(new Runnable() {
                @Override
                public void run() {
                    if (awaitingFirstResponse && outboundChannel == ch) {
                        relayHandler.triggerFallback(ch);
                    }
                }
            }, FIRST_BYTE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        }

        if (ch.isWritable()) {
            wsChannel.config().setAutoRead(true);
        }
        if (wsChannel.isWritable()) {
            ch.config().setAutoRead(true);
        }

        if (trailing != null) {
            if (trailing.isReadable()) {
                relayHandler.forwardPayload(wsChannel, ch, trailing);
            } else {
                ReferenceCountUtil.release(trailing);
            }
        }
    }

    private void handleAttemptFailure(Channel wsChannel, Channel failedChannel, ProxyEndpoint fallback) {
        cancelFirstByteTimer();
        if (failedChannel != null) {
            failedChannel.close();
        }
        if (fallback != null && wsChannel.isActive() && !vlessResponseSent) {
            connectOutbound(wsChannel, fallback, null);
            return;
        }
        connecting = false;
        awaitingFirstResponse = false;
        replayBuffer.reset();
        releasePendingFrames();
        wsChannel.close();
    }

    private void sendVlessResponseHeader(Channel wsChannel) {
        if (!vlessResponseSent && wsChannel.isActive()) {
            vlessResponseSent = true;
            ByteBuf responseHeader = Unpooled.wrappedBuffer(new byte[]{VLESS_VERSION, 0x00});
            wsChannel.writeAndFlush(new BinaryWebSocketFrame(responseHeader));
        }
    }

    private void appendReplayBytes(ByteBuf buf) {
        int readable = buf.readableBytes();
        if (readable <= 0) {
            return;
        }
        int room = MAX_REPLAY_BYTES - replayBuffer.size();
        if (room <= 0) {
            return;
        }
        int toCopy = Math.min(readable, room);
        byte[] tmp = new byte[toCopy];
        buf.getBytes(buf.readerIndex(), tmp);
        replayBuffer.write(tmp, 0, toCopy);
    }

    private void cancelFirstByteTimer() {
        if (firstByteTimer != null) {
            firstByteTimer.cancel(false);
            firstByteTimer = null;
        }
    }

    private static boolean isProxyIpRejection(ByteBuf data) {
        int len = data.readableBytes();
        if (len < 2) {
            return false;
        }
        int idx = data.readerIndex();
        int b0 = data.getUnsignedByte(idx);
        int b1 = data.getUnsignedByte(idx + 1);

        // TLS Fatal Alert (0x15 0x03) on first response: ProxyIP rejected non-CF SNI
        if (b0 == 0x15 && b1 == 0x03) {
            return true;
        }

        // Plain HTTP sent to TLS-443 ProxyIP or Cloudflare origin error (400 / 521 / 522 / 525 / 526)
        if (len >= 12 && b0 == 'H' && b1 == 'T' && data.getUnsignedByte(idx + 2) == 'T' && data.getUnsignedByte(idx + 3) == 'P') {
            int checkLen = Math.min(len, 24);
            byte[] head = new byte[checkLen];
            data.getBytes(idx, head);
            String line = new String(head, StandardCharsets.US_ASCII);
            return line.startsWith("HTTP/1.1 400")
                    || line.startsWith("HTTP/1.0 400")
                    || line.startsWith("HTTP/1.1 521")
                    || line.startsWith("HTTP/1.1 522")
                    || line.startsWith("HTTP/1.1 525")
                    || line.startsWith("HTTP/1.1 526");
        }
        return false;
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
        cancelFirstByteTimer();
        replayBuffer.reset();
        releasePendingFrames();
        if (outboundChannel != null) {
            closeOnFlush(outboundChannel);
            outboundChannel = null;
        }
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        cancelFirstByteTimer();
        replayBuffer.reset();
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

    public enum ProxyType {
        DIRECT,
        PROXY_IP,
        SOCKS5,
        HTTP
    }

    public static final class ProxyEndpoint {
        public final ProxyType type;
        public final String host;
        public final int port;
        public final String username;
        public final String password;

        private ProxyEndpoint(ProxyType type, String host, int port, String username, String password) {
            this.type = type;
            this.host = host;
            this.port = port;
            this.username = username;
            this.password = password;
        }

        public static ProxyEndpoint direct(String host, int port) {
            return new ProxyEndpoint(ProxyType.DIRECT, host, port, null, null);
        }

        public static ProxyEndpoint parse(String raw, int defaultPort) {
            if (raw == null) {
                return null;
            }
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                return null;
            }

            ProxyType type = ProxyType.PROXY_IP;
            int fallbackPort = defaultPort;
            String rest = trimmed;
            String lower = trimmed.toLowerCase(Locale.ROOT);

            if (lower.startsWith("socks5://")) {
                type = ProxyType.SOCKS5;
                fallbackPort = 1080;
                rest = trimmed.substring(9);
            } else if (lower.startsWith("socks://")) {
                type = ProxyType.SOCKS5;
                fallbackPort = 1080;
                rest = trimmed.substring(8);
            } else if (lower.startsWith("http://")) {
                type = ProxyType.HTTP;
                fallbackPort = 8080;
                rest = trimmed.substring(7);
            }

            // Strip any trailing path
            int slashIdx = rest.indexOf('/');
            if (slashIdx >= 0) {
                rest = rest.substring(0, slashIdx);
            }

            String username = null;
            String password = null;
            int atIdx = rest.lastIndexOf('@');
            if (atIdx >= 0) {
                String creds = rest.substring(0, atIdx);
                rest = rest.substring(atIdx + 1);
                int colon = creds.indexOf(':');
                if (colon >= 0) {
                    username = creds.substring(0, colon);
                    password = creds.substring(colon + 1);
                } else {
                    username = creds;
                    password = "";
                }
            }

            String host;
            int port = fallbackPort;

            if (rest.startsWith("[")) {
                int closeBracket = rest.indexOf(']');
                if (closeBracket <= 1) {
                    return null;
                }
                host = rest.substring(1, closeBracket).trim();
                if (closeBracket + 1 < rest.length() && rest.charAt(closeBracket + 1) == ':') {
                    port = parsePort(rest.substring(closeBracket + 2), fallbackPort);
                }
            } else {
                int firstColon = rest.indexOf(':');
                int lastColon = rest.lastIndexOf(':');
                if (firstColon > 0 && firstColon == lastColon) {
                    host = rest.substring(0, firstColon).trim();
                    port = parsePort(rest.substring(firstColon + 1), fallbackPort);
                } else {
                    host = rest.trim();
                }
            }

            if (host.isEmpty() || port < 1 || port > 65535) {
                return null;
            }
            return new ProxyEndpoint(type, host, port, username, password);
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

    private interface HandshakeCallback {
        void onSuccess(Channel channel, ByteBuf trailing);
        void onFailure(Channel channel);
    }

    private final class OutboundRelayHandler extends ChannelInboundHandlerAdapter {

        private final Channel wsChannel;
        private final ProxyEndpoint primary;
        private final ProxyEndpoint fallback;
        private boolean ready = false;
        private boolean detached = false;

        private OutboundRelayHandler(Channel wsChannel, ProxyEndpoint primary, ProxyEndpoint fallback) {
            this.wsChannel = wsChannel;
            this.primary = primary;
            this.fallback = fallback;
        }

        private void markReady() {
            this.ready = true;
        }

        private void triggerFallback(Channel ch) {
            if (detached) {
                return;
            }
            detached = true;
            cancelFirstByteTimer();
            awaitingFirstResponse = false;
            if (outboundChannel == ch) {
                outboundChannel = null;
            }
            ch.close();
            if (fallback != null && wsChannel.isActive() && !vlessResponseSent) {
                connectOutbound(wsChannel, fallback, null);
            } else {
                replayBuffer.reset();
                closeOnFlush(wsChannel);
            }
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (detached || !ready) {
                ReferenceCountUtil.release(msg);
                return;
            }
            if (!(msg instanceof ByteBuf)) {
                ReferenceCountUtil.release(msg);
                return;
            }
            forwardPayload(wsChannel, ctx.channel(), (ByteBuf) msg);
        }

        private void forwardPayload(Channel ws, Channel out, ByteBuf data) {
            if (detached) {
                ReferenceCountUtil.release(data);
                return;
            }
            if (awaitingFirstResponse) {
                if (primary.type == ProxyType.PROXY_IP && fallback != null && isProxyIpRejection(data)) {
                    ReferenceCountUtil.release(data);
                    triggerFallback(out);
                    return;
                }
                cancelFirstByteTimer();
                awaitingFirstResponse = false;
                replayBuffer.reset();
                sendVlessResponseHeader(ws);
            }

            if (ws.isActive()) {
                ws.writeAndFlush(new BinaryWebSocketFrame(data));
                if (!ws.isWritable()) {
                    out.config().setAutoRead(false);
                }
            } else {
                ReferenceCountUtil.release(data);
                out.close();
            }
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
            if (!detached && ready && ctx.channel().isWritable() && wsChannel.isActive()) {
                wsChannel.config().setAutoRead(true);
            }
            super.channelWritabilityChanged(ctx);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            if (detached) {
                return;
            }
            if (!ready) {
                // Handshake handler handles its own failure
                return;
            }
            if (awaitingFirstResponse && fallback != null && !vlessResponseSent) {
                triggerFallback(ctx.channel());
                return;
            }
            cancelFirstByteTimer();
            replayBuffer.reset();
            closeOnFlush(wsChannel);
            super.channelInactive(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            if (detached) {
                return;
            }
            if (awaitingFirstResponse && fallback != null && !vlessResponseSent) {
                triggerFallback(ctx.channel());
                return;
            }
            closeOnFlush(ctx.channel());
        }
    }

    /**
     * Pure Java 8 / Netty 4.0.23 SOCKS5 client handshake (RFC 1928 + RFC 1929 username/password auth).
     */
    private static final class Socks5HandshakeHandler extends ChannelInboundHandlerAdapter {

        private static final int STATE_GREETING = 0;
        private static final int STATE_AUTH = 1;
        private static final int STATE_CONNECT = 2;

        private final ProxyEndpoint proxy;
        private final String targetHost;
        private final int targetPort;
        private final byte targetAddrType;
        private final byte[] targetRawAddr;
        private final HandshakeCallback callback;

        private final ByteBuf acc = Unpooled.buffer(64);
        private int state = STATE_GREETING;
        private boolean finished = false;

        private Socks5HandshakeHandler(ProxyEndpoint proxy, String targetHost, int targetPort,
                                       byte targetAddrType, byte[] targetRawAddr, HandshakeCallback callback) {
            this.proxy = proxy;
            this.targetHost = targetHost;
            this.targetPort = targetPort;
            this.targetAddrType = targetAddrType;
            this.targetRawAddr = targetRawAddr;
            this.callback = callback;
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            ctx.channel().config().setAutoRead(true);
            boolean hasAuth = proxy.username != null && !proxy.username.isEmpty();
            ByteBuf greeting = ctx.alloc().buffer(4);
            greeting.writeByte(0x05); // VER
            if (hasAuth) {
                greeting.writeByte(0x02); // NMETHODS = 2
                greeting.writeByte(0x00); // NO AUTH
                greeting.writeByte(0x02); // USER/PASS
            } else {
                greeting.writeByte(0x01); // NMETHODS = 1
                greeting.writeByte(0x00); // NO AUTH
            }
            ctx.writeAndFlush(greeting);
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (finished) {
                ctx.fireChannelRead(msg);
                return;
            }
            if (!(msg instanceof ByteBuf)) {
                ReferenceCountUtil.release(msg);
                return;
            }
            ByteBuf in = (ByteBuf) msg;
            try {
                acc.writeBytes(in);
            } finally {
                ReferenceCountUtil.release(in);
            }

            if (state == STATE_GREETING) {
                if (acc.readableBytes() < 2) {
                    return;
                }
                byte ver = acc.readByte();
                byte method = acc.readByte();
                if (ver != 0x05) {
                    fail(ctx);
                    return;
                }
                if (method == 0x00) {
                    sendConnectRequest(ctx);
                    state = STATE_CONNECT;
                } else if (method == 0x02 && proxy.username != null) {
                    byte[] userBytes = proxy.username.getBytes(StandardCharsets.UTF_8);
                    byte[] passBytes = (proxy.password != null ? proxy.password : "").getBytes(StandardCharsets.UTF_8);
                    if (userBytes.length > 255 || passBytes.length > 255) {
                        fail(ctx);
                        return;
                    }
                    ByteBuf auth = ctx.alloc().buffer(3 + userBytes.length + passBytes.length);
                    auth.writeByte(0x01);
                    auth.writeByte(userBytes.length);
                    auth.writeBytes(userBytes);
                    auth.writeByte(passBytes.length);
                    auth.writeBytes(passBytes);
                    ctx.writeAndFlush(auth);
                    state = STATE_AUTH;
                } else {
                    fail(ctx);
                    return;
                }
            }

            if (state == STATE_AUTH) {
                if (acc.readableBytes() < 2) {
                    return;
                }
                acc.readByte(); // subnegotiation version
                byte status = acc.readByte();
                if (status != 0x00) {
                    fail(ctx);
                    return;
                }
                sendConnectRequest(ctx);
                state = STATE_CONNECT;
            }

            if (state == STATE_CONNECT) {
                if (acc.readableBytes() < 4) {
                    return;
                }
                int rIdx = acc.readerIndex();
                byte ver = acc.getByte(rIdx);
                byte rep = acc.getByte(rIdx + 1);
                byte atyp = acc.getByte(rIdx + 3);
                if (ver != 0x05 || rep != 0x00) {
                    fail(ctx);
                    return;
                }
                int needed;
                if (atyp == 0x01) {
                    needed = 4 + 4 + 2;
                } else if (atyp == 0x04) {
                    needed = 4 + 16 + 2;
                } else if (atyp == 0x03) {
                    if (acc.readableBytes() < 5) {
                        return;
                    }
                    int dLen = acc.getUnsignedByte(rIdx + 4);
                    needed = 4 + 1 + dLen + 2;
                } else {
                    fail(ctx);
                    return;
                }
                if (acc.readableBytes() < needed) {
                    return;
                }
                acc.skipBytes(needed);
                ByteBuf trailing = acc.isReadable() ? acc.readBytes(acc.readableBytes()) : null;
                finished = true;
                ReferenceCountUtil.release(acc);
                ctx.pipeline().remove(this);
                callback.onSuccess(ctx.channel(), trailing);
            }
        }

        private void sendConnectRequest(ChannelHandlerContext ctx) {
            ByteBuf req = ctx.alloc().buffer(64);
            req.writeByte(0x05); // VER
            req.writeByte(0x01); // CMD = CONNECT
            req.writeByte(0x00); // RSV
            if (targetAddrType == ADDR_TYPE_IPV4 && targetRawAddr != null && targetRawAddr.length == 4) {
                req.writeByte(0x01);
                req.writeBytes(targetRawAddr);
            } else if (targetAddrType == ADDR_TYPE_IPV6 && targetRawAddr != null && targetRawAddr.length == 16) {
                req.writeByte(0x04);
                req.writeBytes(targetRawAddr);
            } else {
                byte[] hostBytes = targetHost.getBytes(StandardCharsets.UTF_8);
                req.writeByte(0x03);
                req.writeByte(hostBytes.length);
                req.writeBytes(hostBytes);
            }
            req.writeShort(targetPort);
            ctx.writeAndFlush(req);
        }

        private void fail(ChannelHandlerContext ctx) {
            if (!finished) {
                finished = true;
                ReferenceCountUtil.release(acc);
                callback.onFailure(ctx.channel());
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            fail(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            fail(ctx);
        }
    }

    /**
     * Pure Java 8 / Netty 4.0.23 HTTP CONNECT client handshake with optional Basic Proxy-Authorization.
     */
    private static final class HttpConnectHandshakeHandler extends ChannelInboundHandlerAdapter {

        private final ProxyEndpoint proxy;
        private final String targetHost;
        private final int targetPort;
        private final HandshakeCallback callback;

        private final ByteBuf acc = Unpooled.buffer(256);
        private boolean finished = false;

        private HttpConnectHandshakeHandler(ProxyEndpoint proxy, String targetHost, int targetPort, HandshakeCallback callback) {
            this.proxy = proxy;
            this.targetHost = targetHost;
            this.targetPort = targetPort;
            this.callback = callback;
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            ctx.channel().config().setAutoRead(true);
            String hostPort = targetHost.contains(":") ? ("[" + targetHost + "]:" + targetPort) : (targetHost + ":" + targetPort);
            StringBuilder sb = new StringBuilder();
            sb.append("CONNECT ").append(hostPort).append(" HTTP/1.1\r\n");
            sb.append("Host: ").append(hostPort).append("\r\n");
            if (proxy.username != null && !proxy.username.isEmpty()) {
                String rawCreds = proxy.username + ":" + (proxy.password != null ? proxy.password : "");
                String b64 = Base64.getEncoder().encodeToString(rawCreds.getBytes(StandardCharsets.UTF_8));
                sb.append("Proxy-Authorization: Basic ").append(b64).append("\r\n");
            }
            sb.append("Proxy-Connection: Keep-Alive\r\n\r\n");
            ctx.writeAndFlush(Unpooled.copiedBuffer(sb.toString(), StandardCharsets.US_ASCII));
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (finished) {
                ctx.fireChannelRead(msg);
                return;
            }
            if (!(msg instanceof ByteBuf)) {
                ReferenceCountUtil.release(msg);
                return;
            }
            ByteBuf in = (ByteBuf) msg;
            try {
                if (acc.readableBytes() + in.readableBytes() > 16384) {
                    fail(ctx);
                    return;
                }
                acc.writeBytes(in);
            } finally {
                ReferenceCountUtil.release(in);
            }

            int headerEnd = findHeaderEnd(acc);
            if (headerEnd < 0) {
                return;
            }

            int headerLen = headerEnd - acc.readerIndex();
            byte[] headerBytes = new byte[headerLen];
            acc.readBytes(headerBytes);
            String headerText = new String(headerBytes, StandardCharsets.US_ASCII);
            int firstLineEnd = headerText.indexOf("\r\n");
            String statusLine = firstLineEnd > 0 ? headerText.substring(0, firstLineEnd) : headerText;

            if (!statusLine.contains(" 200")) {
                fail(ctx);
                return;
            }

            ByteBuf trailing = acc.isReadable() ? acc.readBytes(acc.readableBytes()) : null;
            finished = true;
            ReferenceCountUtil.release(acc);
            ctx.pipeline().remove(this);
            callback.onSuccess(ctx.channel(), trailing);
        }

        private static int findHeaderEnd(ByteBuf buf) {
            int start = buf.readerIndex();
            int end = buf.writerIndex();
            for (int i = start; i <= end - 4; i++) {
                if (buf.getByte(i) == '\r' && buf.getByte(i + 1) == '\n'
                        && buf.getByte(i + 2) == '\r' && buf.getByte(i + 3) == '\n') {
                    return i + 4;
                }
            }
            return -1;
        }

        private void fail(ChannelHandlerContext ctx) {
            if (!finished) {
                finished = true;
                ReferenceCountUtil.release(acc);
                callback.onFailure(ctx.channel());
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            fail(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            fail(ctx);
        }
    }
}
