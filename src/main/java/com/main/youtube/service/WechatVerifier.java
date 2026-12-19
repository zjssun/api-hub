package com.main.youtube.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** 每次解析、创建任务和取件各自使用新的 wx.login code，不把微信的会话密钥发给客户端。 */
@Service
public class WechatVerifier {
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).build();
    private final ObjectMapper mapper;
    private final String appId;
    private final String secret;

    public WechatVerifier(ObjectMapper mapper, @Value("${wechat.app-id}") String appId,
                          @Value("${wechat.app-secret}") String secret) {
        this.mapper = mapper;
        this.appId = appId;
        this.secret = secret;
    }

    public String verify(String code) {
        if (code == null || !code.matches("[a-zA-Z0-9_-]{8,128}")) throw denied();
        if (!StringUtils.hasText(appId) || !StringUtils.hasText(secret)) throw unavailable();
        try {
            var uri = UriComponentsBuilder.fromUriString("https://api.weixin.qq.com/sns/jscode2session")
                    .queryParam("appid", "{appId}").queryParam("secret", "{secret}")
                    .queryParam("js_code", "{code}").queryParam("grant_type", "authorization_code")
                    .encode().buildAndExpand(appId, secret, code).toUri();
            var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(8)).GET().build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) throw unavailable();
            return verifiedOpenId(mapper.readTree(response.body()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (IOException | IllegalArgumentException e) {
            // 异常可能包含带 AppSecret 的请求地址，禁止透传或记录原始异常。
            throw unavailable();
        }
    }

    static String verifiedOpenId(JsonNode result) {
        if (result == null || !result.isObject()) throw unavailable();
        int error = result.has("errcode") ? result.path("errcode").asInt(-1) : 0;
        if (error == 40029 || error == 40163) throw denied();
        String openId = result.path("openid").textValue();
        if (error != 0 || !StringUtils.hasText(openId)) throw unavailable();
        return openId;
    }

    public static AccessError denied() {
        return new AccessError(HttpStatus.FORBIDDEN, "请通过最新版微信小程序操作");
    }

    private static AccessError unavailable() {
        return new AccessError(HttpStatus.SERVICE_UNAVAILABLE, "微信身份校验暂不可用，请稍后重试");
    }

    public static class AccessError extends RuntimeException {
        public final HttpStatus status;

        private AccessError(HttpStatus status, String message) {
            super(message);
            this.status = status;
        }
    }
}
