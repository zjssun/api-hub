package com.main.service;

import com.main.entity.po.User;
import com.main.mappers.UserMapper;
import com.main.redis.RedisUtils;
import jakarta.mail.internet.InternetAddress;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AuthMailTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void verificationMailUsesUtcPlusEightWithoutShiftingTheInstant(boolean reset) throws Exception {
        UserMapper users = mock();
        RedisUtils<Object> redis = mock();
        JavaMailSender sender = mock();
        var message = new JavaMailSenderImpl().createMimeMessage();
        when(sender.createMimeMessage()).thenReturn(message);
        var auth = new AuthService(users, redis, sender, mock(), "sender@example.org");
        String email = "recipient@example.org";
        Instant before = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        if (reset) {
            when(users.findByEmail(email)).thenReturn(new User());
            auth.sendResetCode(email);
        } else {
            auth.sendRegisterCode(email, "测试昵称");
        }
        verify(sender).send(message);
        message.saveChanges();
        assertEquals("油管阿特", ((InternetAddress) message.getFrom()[0]).getPersonal());
        assertEquals("【油管阿特】" + (reset ? "重置密码验证码" : "注册验证码"), message.getSubject());
        assertTrue(message.getHeader("Date", null).endsWith(" +0800"));
        Instant sent = message.getSentDate().toInstant();
        assertFalse(sent.isBefore(before));
        assertFalse(sent.isAfter(Instant.now()));
        verify(redis).setex(eq((reset ? "vc:reset:" : "vc:reg:") + email), anyString(), eq(300_000L));
    }
}
