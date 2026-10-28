package com.documind.foundation.http;

import com.documind.foundation.exceptions.ServiceException;
import okhttp3.*;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.net.*;
import java.util.*;

/** 只供用户提交的文件 URL 使用，模型等受信任服务仍使用原客户端。 */
@Component
public class PublicFileHttpClient extends HttpClientHelper {
    public PublicFileHttpClient(@Qualifier("syncHttpClient") OkHttpClient client) {
        super(client.newBuilder().followRedirects(false).followSslRedirects(false)
                .proxy(Proxy.NO_PROXY).cookieJar(CookieJar.NO_COOKIES)
                .authenticator(okhttp3.Authenticator.NONE).proxyAuthenticator(okhttp3.Authenticator.NONE)
                .dns(host -> {
                    var addresses = Arrays.asList(InetAddress.getAllByName(host));
                    for (var address : addresses) requirePublic(address);
                    return addresses;
                }).build());
    }

    @Override
    protected Response execute(Request request) throws IOException {
        for (int hop = 0; hop <= 5; hop++) {
            requireHttpUrl(request.url());
            // 字面量 IP 也在发起连接前检查；真正连接的 DNS 再次过滤，防止重绑定。
            for (var address : InetAddress.getAllByName(request.url().host())) requirePublic(address);
            Response response = super.execute(request);
            if (!response.isRedirect()) {
                if (!response.isSuccessful()) {
                    int code = response.code(); response.close();
                    throw new ServiceException("远程文件请求失败: HTTP " + code);
                }
                return response;
            }
            String location = response.header("Location");
            HttpUrl next = location == null ? null : request.url().resolve(location);
            response.close();
            if (next == null) throw new ServiceException("远程文件重定向地址无效");
            // 不向重定向目标传播任何认证信息或调用方自定义头。
            request = request.newBuilder().url(next).headers(new Headers.Builder().build()).build();
        }
        throw new ServiceException("远程文件重定向次数过多");
    }

    static void requireHttpUrl(HttpUrl url) {
        if (!(url.scheme().equals("http") || url.scheme().equals("https"))
                || !url.username().isEmpty() || !url.password().isEmpty())
            throw new ServiceException("文件 URL 仅支持不含凭据的 HTTP/HTTPS 地址");
    }

    static void requirePublic(InetAddress address) {
        byte[] bytes = address.getAddress();
        boolean blocked = address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress();
        if (bytes.length == 4) {
            int a=bytes[0]&255, b=bytes[1]&255, c=bytes[2]&255;
            blocked |= a==0 || a>=224 || a==100 && b>=64 && b<=127
                    || a==198 && (b==18 || b==19) || a==192 && b==0 && (c==0 || c==2)
                    || a==198 && b==51 && c==100 || a==203 && b==0 && c==113;
        } else {
            blocked |= (bytes[0]&0xe0)!=0x20 || (bytes[0]&0xfe)==0xfc || (bytes[0]&255)==0x20 && (bytes[1]&255)==1
                    && (bytes[2]&255)==0x0d && (bytes[3]&255)==0xb8;
        }
        if (blocked) throw new ServiceException("文件 URL 不允许访问内网、本机或保留地址");
    }
}
