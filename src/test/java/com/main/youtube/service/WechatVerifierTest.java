package com.main.youtube.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.main.service.AuthService;
import com.main.youtube.controller.YoutubeController;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class WechatVerifierTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final DownloadService downloads = mock();
    private final YtDlpService parser = mock();

    private MockMvc mvc(WechatVerifier verifier) {
        AuthService auth = mock();
        when(auth.resolveToken(null)).thenReturn(null);
        return MockMvcBuilders.standaloneSetup(
                new YoutubeController(parser, downloads, auth, mock(), verifier)).build();
    }

    @Test
    void strictModeBlocksDirectCallsBeforeAnyWorkEvenWithApiKey() throws Exception {
        MockMvc mvc = mvc(new WechatVerifier(mapper, "app", "secret"));
        for (String route : new String[]{"resolve", "download"}) {
            mvc.perform(post("/api/youtube/" + route).header("X-Api-Key", "test-key")
                    .contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().isForbidden());
        }
        mvc.perform(get("/api/youtube/jobs")).andExpect(status().isNotFound());
        mvc.perform(get("/api/youtube/jobs/example/file").header("X-Save-Token", "token")
                .header("Range", "bytes=0-5")).andExpect(status().isForbidden());
        mvc.perform(get("/api/youtube/jobs/example/file?offset=0&length=6"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(downloads, parser);
    }

    @Test
    void missingConfigNeverSkipsVerification() throws Exception {
        var verifier = new WechatVerifier(mapper, "", "");
        assertThrows(WechatVerifier.AccessError.class, () -> verifier.verify(null));
        mvc(verifier).perform(get("/api/youtube/jobs/example/file").header("X-WX-Code", "testcode123"))
                .andExpect(status().isServiceUnavailable());
        verifyNoInteractions(downloads);
    }

    @Test
    void malformedCodesAreRejected() {
        var verifier = new WechatVerifier(mapper, "app", "secret");
        assertThrows(WechatVerifier.AccessError.class, () -> verifier.verify(""));
        assertThrows(WechatVerifier.AccessError.class, () -> verifier.verify("invalid"));
    }

    @Test
    void acceptsOnlySuccessfulWechatResponseWithOpenId() {
        assertEquals("owner", WechatVerifier.verifiedOpenId(mapper.createObjectNode().put("openid", "owner")));
        for (int error : new int[]{40029, 40163}) {
            var result = mapper.createObjectNode().put("errcode", error).put("openid", "owner");
            assertEquals(HttpStatus.FORBIDDEN, assertThrows(WechatVerifier.AccessError.class,
                    () -> WechatVerifier.verifiedOpenId(result)).status);
        }
        assertThrows(WechatVerifier.AccessError.class, () -> WechatVerifier.verifiedOpenId(mapper.createObjectNode()));
    }

    @Test
    void submissionBindsVerifiedOwner() throws Exception {
        WechatVerifier verifier = mock();
        when(verifier.verify("test-code")).thenReturn("owner");
        mvc(verifier).perform(post("/api/youtube/download").header("X-WX-Code", "test-code")
                        .header("X-Visitor-Id", "v").contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk());
        verify(downloads).submit(any(), isNull(), eq("v"), eq("owner"));
    }
}
