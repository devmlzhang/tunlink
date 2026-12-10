/*
 * Copyright 2026 Tunlink Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.tunlink.server.web;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;

/**
 * /ws/realtime WebSocket 会话处理器：握手完成后校验登录 token
 * （复用 REST 会话体系，cookie 方式），通过则加入实时广播组；
 * 校验失败直接断开（前端按未登录处理）。客户端上行帧一律忽略。
 *
 */
public class RealtimeSocketHandler extends SimpleChannelInboundHandler<TextWebSocketFrame> {

    private static final Logger LOG = LoggerFactory.getLogger(RealtimeSocketHandler.class);

    private final RealtimeBroadcaster broadcaster;
    private final SessionManager sessions;

    public RealtimeSocketHandler(RealtimeBroadcaster broadcaster, SessionManager sessions) {
        this.broadcaster = broadcaster;
        this.sessions = sessions;
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof WebSocketServerProtocolHandler.HandshakeComplete handshake) {
            String token = sessions.tokenOf(handshake.requestHeaders());
            if (token == null || !sessions.validate(token)) {
                LOG.info("realtime ws rejected, invalid token, {}", ctx.channel());
                ctx.close();
                return;
            }
            broadcaster.join(ctx.channel());
            ctx.channel().closeFuture().addListener(f -> broadcaster.leave(ctx.channel()));
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, TextWebSocketFrame msg) {
        // 服务端单向推送，忽略客户端上行帧
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        LOG.debug("realtime ws exception, close {}, {}", ctx.channel(), cause.toString());
        ctx.close();
    }
}
