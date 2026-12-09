package com.aethertunnel.paper;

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
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.util.ReferenceCountUtil;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Pure Java 8 / Netty 4.0.23 authenticated SOCKS5 server (RFC 1928 + RFC 1929)
 * multiplexed on the same port for one-click Telegram Proxy (tg://socks & t.me/socks).
 */
public class TelegramSocks5Handler extends ChannelInboundHandlerAdapter {

    private static final int STATE_GREETING = 0;
    private static final int STATE_AUTH = 1;
    private static final int STATE_REQUEST = 2;
    private static final int STATE_CONNECTING = 3;
    private static final int STATE_RELAY = 4;

    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int MAX_BUFFER_BYTES = 16384;

    private final ConfigManager configManager;
    private final ChannelGroup activeChannels;
    private final ByteBuf acc = Unpooled.buffer(128);

    private int state = STATE_GREETING;
    private Channel outboundChannel;

    public TelegramSocks5Handler(ConfigManager configManager, ChannelGroup activeChannels) {
        this.configManager = configManager;
        this.activeChannels = activeChannels;
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof IdleStateEvent) {
            ctx.close();
            return;
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        if (!(msg instanceof ByteBuf)) {
            ReferenceCountUtil.release(msg);
            return;
        }
        ByteBuf in = (ByteBuf) msg;

        if (state == STATE_RELAY) {
            if (outboundChannel != null && outboundChannel.isActive()) {
                outboundChannel.writeAndFlush(in);
                if (!outboundChannel.isWritable()) {
                    ctx.channel().config().setAutoRead(false);
                }
            } else {
                ReferenceCountUtil.release(in);
                ctx.close();
            }
            return;
        }

        if (state == STATE_CONNECTING) {
            ReferenceCountUtil.release(in);
            return;
        }

        try {
            if (acc.readableBytes() + in.readableBytes() > MAX_BUFFER_BYTES) {
                ctx.close();
                return;
            }
            acc.writeBytes(in);
        } finally {
            ReferenceCountUtil.release(in);
        }

        processHandshake(ctx);
    }

    private void processHandshake(ChannelHandlerContext ctx) {
        if (state == STATE_GREETING) {
            if (acc.readableBytes() < 2) {
                return;
            }
            int rIdx = acc.readerIndex();
            byte ver = acc.getByte(rIdx);
            int nMethods = acc.getUnsignedByte(rIdx + 1);
            if (ver != 0x05 || nMethods < 1) {
                ctx.close();
                return;
            }
            if (acc.readableBytes() < 2 + nMethods) {
                return;
            }
            acc.skipBytes(2);
            boolean supportsUserPass = false;
            for (int i = 0; i < nMethods; i++) {
                if (acc.readByte() == 0x02) {
                    supportsUserPass = true;
                }
            }
            if (!supportsUserPass) {
                ctx.writeAndFlush(Unpooled.wrappedBuffer(new byte[]{0x05, (byte) 0xFF}))
                        .addListener(ChannelFutureListener.CLOSE);
                return;
            }
            ctx.writeAndFlush(Unpooled.wrappedBuffer(new byte[]{0x05, 0x02}));
            state = STATE_AUTH;
        }

        if (state == STATE_AUTH) {
            if (acc.readableBytes() < 2) {
                return;
            }
            int rIdx = acc.readerIndex();
            byte authVer = acc.getByte(rIdx);
            int uLen = acc.getUnsignedByte(rIdx + 1);
            if (authVer != 0x01) {
                ctx.close();
                return;
            }
            if (acc.readableBytes() < 2 + uLen + 1) {
                return;
            }
            int pLen = acc.getUnsignedByte(rIdx + 2 + uLen);
            if (acc.readableBytes() < 2 + uLen + 1 + pLen) {
                return;
            }
            acc.skipBytes(2);
            byte[] uBytes = new byte[uLen];
            acc.readBytes(uBytes);
            acc.skipBytes(1);
            byte[] pBytes = new byte[pLen];
            acc.readBytes(pBytes);

            byte[] expectedUser = configManager.getTelegramUser().getBytes(StandardCharsets.UTF_8);
            byte[] expectedPass = configManager.getTelegramPass().getBytes(StandardCharsets.UTF_8);

            boolean ok = MessageDigest.isEqual(expectedUser, uBytes)
                    && MessageDigest.isEqual(expectedPass, pBytes);
            if (!ok) {
                ctx.writeAndFlush(Unpooled.wrappedBuffer(new byte[]{0x01, 0x01}))
                        .addListener(ChannelFutureListener.CLOSE);
                return;
            }
            ctx.writeAndFlush(Unpooled.wrappedBuffer(new byte[]{0x01, 0x00}));
            state = STATE_REQUEST;
        }

        if (state == STATE_REQUEST) {
            if (acc.readableBytes() < 4) {
                return;
            }
            int rIdx = acc.readerIndex();
            byte ver = acc.getByte(rIdx);
            byte cmd = acc.getByte(rIdx + 1);
            byte atyp = acc.getByte(rIdx + 3);
            if (ver != 0x05) {
                ctx.close();
                return;
            }
            if (cmd != 0x01) {
                // Only TCP CONNECT supported
                sendReplyAndClose(ctx, (byte) 0x07);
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
                sendReplyAndClose(ctx, (byte) 0x08);
                return;
            }

            if (acc.readableBytes() < needed) {
                return;
            }

            acc.skipBytes(4);
            String targetHost;
            try {
                if (atyp == 0x01) {
                    byte[] ipv4 = new byte[4];
                    acc.readBytes(ipv4);
                    targetHost = InetAddress.getByAddress(ipv4).getHostAddress();
                } else if (atyp == 0x04) {
                    byte[] ipv6 = new byte[16];
                    acc.readBytes(ipv6);
                    targetHost = InetAddress.getByAddress(ipv6).getHostAddress();
                } else {
                    int dLen = acc.readUnsignedByte();
                    byte[] dom = new byte[dLen];
                    acc.readBytes(dom);
                    targetHost = new String(dom, StandardCharsets.UTF_8);
                }
            } catch (UnknownHostException e) {
                sendReplyAndClose(ctx, (byte) 0x04);
                return;
            }
            int targetPort = acc.readUnsignedShort();

            state = STATE_CONNECTING;
            ctx.channel().config().setAutoRead(false);
            activeChannels.add(ctx.channel());
            connectTarget(ctx, targetHost, targetPort);
        }
    }

    private void connectTarget(final ChannelHandlerContext ctx, String targetHost, int targetPort) {
        final Channel clientChannel = ctx.channel();
        Bootstrap bootstrap = new Bootstrap();
        bootstrap.group(clientChannel.eventLoop())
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
                        ch.pipeline().addLast("tg-outbound-relay", new OutboundRelayHandler(clientChannel));
                    }
                });

        bootstrap.connect(targetHost, targetPort).addListener(new ChannelFutureListener() {
            @Override
            public void operationComplete(ChannelFuture future) {
                if (!future.isSuccess()) {
                    if (future.channel() != null) {
                        future.channel().close();
                    }
                    sendReplyAndClose(ctx, (byte) 0x05);
                    return;
                }
                if (!clientChannel.isActive()) {
                    future.channel().close();
                    return;
                }

                outboundChannel = future.channel();
                state = STATE_RELAY;

                // Send SOCKS5 success reply: VER=5, REP=0, RSV=0, ATYP=1, BND.ADDR=0.0.0.0, BND.PORT=0
                byte[] reply = new byte[]{0x05, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00};
                clientChannel.writeAndFlush(Unpooled.wrappedBuffer(reply));

                if (acc.isReadable()) {
                    ByteBuf remaining = acc.readBytes(acc.readableBytes());
                    outboundChannel.writeAndFlush(remaining);
                }
                acc.discardReadBytes();

                if (outboundChannel.isWritable()) {
                    clientChannel.config().setAutoRead(true);
                }
                if (clientChannel.isWritable()) {
                    outboundChannel.config().setAutoRead(true);
                }
            }
        });
    }

    private void sendReplyAndClose(ChannelHandlerContext ctx, byte rep) {
        if (ctx.channel().isActive()) {
            byte[] reply = new byte[]{0x05, rep, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00};
            ctx.writeAndFlush(Unpooled.wrappedBuffer(reply)).addListener(ChannelFutureListener.CLOSE);
        }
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
        releaseAcc();
        if (outboundChannel != null) {
            closeOnFlush(outboundChannel);
            outboundChannel = null;
        }
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        releaseAcc();
        closeOnFlush(ctx.channel());
    }

    private void releaseAcc() {
        if (acc.refCnt() > 0) {
            ReferenceCountUtil.release(acc);
        }
    }

    private static void closeOnFlush(Channel ch) {
        if (ch != null && ch.isActive()) {
            ch.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
        }
    }

    private static final class OutboundRelayHandler extends ChannelInboundHandlerAdapter {
        private final Channel clientChannel;

        private OutboundRelayHandler(Channel clientChannel) {
            this.clientChannel = clientChannel;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (!(msg instanceof ByteBuf)) {
                ReferenceCountUtil.release(msg);
                return;
            }
            if (clientChannel.isActive()) {
                clientChannel.writeAndFlush(msg);
                if (!clientChannel.isWritable()) {
                    ctx.channel().config().setAutoRead(false);
                }
            } else {
                ReferenceCountUtil.release(msg);
                ctx.close();
            }
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
            if (ctx.channel().isWritable() && clientChannel.isActive()) {
                clientChannel.config().setAutoRead(true);
            }
            super.channelWritabilityChanged(ctx);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            closeOnFlush(clientChannel);
            super.channelInactive(ctx);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            closeOnFlush(ctx.channel());
        }
    }
}
