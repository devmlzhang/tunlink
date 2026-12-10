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

package org.tunlink.server.handler;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOption;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.util.concurrent.ScheduledFuture;

/**
 * 访客友好错误页处理器：穿透不可达时，若访客首包为 HTTP 请求则返回可读的错误页，否则关闭连接。
 *
 * <p>背景：TCP 端口映射的后端连接失败、客户端离线等场景下，原逻辑直接关闭访客连接，
 * 浏览器只能看到 ERR_CONNECTION_RESET，用户无法判断故障原因。
 * 由于访客连接建立时 AUTO_READ=false（等待数据通道绑定），失败发生时请求数据尚未被读取，
 * 因此可在关闭前窥探首包：识别为 HTTP 请求则应答 502/404 错误页（含原因与建议，不暴露内网目标），
 * 非 HTTP 流量（如自定义 TCP 协议）保持原语义直接关闭。
 *
 * <p>用法：失败时调用 {@link #backendFail}（延迟判定，窥探首包）或
 * {@link #writeAndClose}（已确认 HTTP 上下文，直接应答），再恢复 AUTO_READ。
 *
 */
public class VisitorErrorPageHandler extends SimpleChannelInboundHandler<ByteBuf> {

    private static final Logger LOG = LoggerFactory.getLogger(VisitorErrorPageHandler.class);

    /** 等待访客首包的超时时间：超时未收到数据则直接关闭（非 HTTP 客户端可能不先发数据） */
    private static final long FIRST_BYTE_TIMEOUT_SECONDS = 3;

    private final String reason;
    private final int status;
    private final String title;

    private VisitorErrorPageHandler(String reason, int status, String title) {
        this.reason = reason;
        this.status = status;
        this.title = title;
    }

    /**
     * 后端不可达时接入：窥探访客首包，HTTP 请求返回错误页，否则关闭。
     * 调用前访客处于 AUTO_READ=false（请求数据未被读取），本方法恢复读取。
     */
    public static void backendFail(Channel userChannel, String reason) {
        userChannel.pipeline().addFirst(new VisitorErrorPageHandler(
                reason, 502, "穿透服务暂时不可用"));
        userChannel.config().setOption(ChannelOption.AUTO_READ, true);
        // 超时未收到首包直接关闭（非 HTTP 客户端可能不先发数据）
        ScheduledFuture<?> task = userChannel.eventLoop().schedule(
                (Runnable) userChannel::close, FIRST_BYTE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        userChannel.closeFuture().addListener(f -> task.cancel(false));
    }

    /**
     * 已确认 HTTP 上下文的直接应答（如 vhost 域名无映射/客户端离线），应答后关闭连接。
     */
    public static void writeAndClose(Channel channel, int status, String title, String reason) {
        channel.writeAndFlush(response(status, title, reason))
                .addListener(ChannelFutureListener.CLOSE);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
        if (!looksLikeHttp(msg)) {
            // 非 HTTP 流量（自定义 TCP 协议）：无法注入应答，保持原语义关闭
            ctx.close();
            return;
        }
        ctx.writeAndFlush(response(status, title, reason))
                .addListener(ChannelFutureListener.CLOSE);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        LOG.debug("visitor error page exception, close {}", ctx.channel(), cause);
        ctx.close();
    }

    /**
     * 判断首包是否为 HTTP 请求方法（GET/POST/HEAD 等 + 空格）；不足 8 字节时等待下一个包。
     */
    private boolean looksLikeHttp(ByteBuf buf) {
        int n = Math.min(buf.readableBytes(), 8);
        if (n < 4) {
            return true; // 数据不足，继续等待
        }
        byte[] bytes = new byte[n];
        buf.getBytes(buf.readerIndex(), bytes);
        String head = new String(bytes, StandardCharsets.US_ASCII);
        return head.startsWith("GET ") || head.startsWith("POST ") || head.startsWith("HEAD ")
                || head.startsWith("PUT ") || head.startsWith("DELETE ") || head.startsWith("OPTIONS ")
                || head.startsWith("PATCH ") || head.startsWith("TRACE ") || head.startsWith("CONNECT ");
    }

    /**
     * 构造错误页 HTTP 响应（中文友好页，含原因/修复建议；不展示内网目标，避免向访客泄露内网拓扑）。
     */
    private static ByteBuf response(int status, String title, String reason) {
        String body = "<!DOCTYPE html>"
                + "<html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>" + status + " " + title + "</title>"
                + "<style>body{margin:0;font-family:-apple-system,'PingFang SC','Microsoft YaHei',sans-serif;"
                + "background:#f5f7fa;color:#333;display:flex;align-items:center;justify-content:center;min-height:100vh}"
                + ".card{max-width:600px;margin:24px;padding:40px 44px;background:#fff;border-radius:12px;"
                + "box-shadow:0 4px 24px rgba(0,0,0,.08)}"
                + "h1{font-size:52px;margin:0;color:#e6a23c}h2{font-size:20px;margin:14px 0 20px}"
                + "p{color:#666;line-height:1.9;font-size:14px;margin:8px 0}"
                + "code{background:#f0f2f5;padding:2px 8px;border-radius:4px;font-size:13px;color:#c7254e}"
                + ".tip{margin-top:20px;padding-top:16px;border-top:1px solid #eee;color:#aaa;font-size:12px}</style></head>"
                + "<body><div class=\"card\"><h1>" + status + "</h1><h2>" + title + "</h2>"
                + "<p><b>失败原因：</b>" + reason + "</p>"
                + "<p><b>处理建议：</b>请确认内网服务已启动、监听地址与端口正确，且代理客户端在线；"
                + "修复后直接刷新本页即可，无需重启服务端。</p>"
                + "<div class=\"tip\">tunlink 内网穿透 · " + new java.util.Date() + "</div>"
                + "</div></body></html>";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + status + " " + httpStatusText(status) + "\r\n"
                + "Content-Type: text/html; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n"
                + "Cache-Control: no-store\r\n"
                + "\r\n";
        return Unpooled.wrappedBuffer(head.getBytes(StandardCharsets.UTF_8), bytes);
    }

    private static String httpStatusText(int status) {
        return status == 404 ? "Not Found" : "Bad Gateway";
    }
}
