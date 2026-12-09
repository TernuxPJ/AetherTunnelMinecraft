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
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.util.ReferenceCountUtil;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.Queue;

public class VlessWebSocketHandler extends SimpleChannelInboundHandler<BinaryWebSocketFrame> {

    private static final byte VLESS_VERSION = 0x00;
    private static final byte CMD_TCP = 0x01;
    private static final byte ADDR_TYPE_IPV4 = 0x01;
    private static final byte ADDR_TYPE_DOMAIN = 0x02;
    private static final byte ADDR_TYPE_IPV6 = 0x03;

    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int MAX_PENDING_BYTES = 1024 * 1024; // 1 MB cap while connecting

    private final byte[] expectedUuid;
    private final ChannelGroup activeChannels;
    private final Queue<ByteBuf> pendingClientFrames = new ArrayDeque<ByteBuf>();

    private boolean headerParsed = false;
    private boolean connecting = false;
    private int pendingBytes = 0;
    private Channel outboundChannel;

    public VlessWebSocketHandler(byte[] expectedUuid, ChannelGroup activeChannels) {
        this.expectedUuid = expectedUuid;
        this.activeChannels = activeChannels;
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt == WebSocketServerProtocolHandler.ServerHandshakeStateEvent.HANDSHAKE_COMPLETE) {
            activeChannels.add(ctx.channel());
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
        // Minimum header: 1 (ver) + 16 (uuid) + 1 (addons len) + 1 (cmd) + 2 (port) + 1 (atyp) = 22 bytes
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
        if (!MessageDigest.isEqual(expectedUuid, clientUuid)) {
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

        bootstrap.connect(targetHost, targetPort).addListener(new ChannelFutureListener() {
            @Override
            public void operationComplete(ChannelFuture future) {
                connecting = false;
                if (!future.isSuccess() || !wsChannel.isActive()) {
                    releasePendingFrames();
                    if (future.channel() != null) {
                        future.channel().close();
                    }
                    wsChannel.close();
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

    public static final class HttpPathValidationHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

        private final String expectedPath;

        public HttpPathValidationHandler(String expectedPath) {
            this.expectedPath = expectedPath;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest req) {
            if (!req.getDecoderResult().isSuccess()) {
                sendErrorAndClose(ctx, HttpResponseStatus.BAD_REQUEST);
                return;
            }
            if (!HttpMethod.GET.equals(req.getMethod())) {
                sendErrorAndClose(ctx, HttpResponseStatus.METHOD_NOT_ALLOWED);
                return;
            }
            String uri = req.getUri();
            if (uri == null || !expectedPath.equals(uri)) {
                sendErrorAndClose(ctx, HttpResponseStatus.NOT_FOUND);
                return;
            }
            ctx.fireChannelRead(req.retain());
            ctx.pipeline().remove(this);
        }

        private void sendErrorAndClose(ChannelHandlerContext ctx, HttpResponseStatus status) {
            FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status);
            response.headers().set(HttpHeaders.Names.CONTENT_LENGTH, 0);
            response.headers().set(HttpHeaders.Names.CONNECTION, HttpHeaders.Values.CLOSE);
            ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            ctx.close();
        }
    }
}
