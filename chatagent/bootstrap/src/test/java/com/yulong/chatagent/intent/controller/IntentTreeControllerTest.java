package com.yulong.chatagent.intent.controller;

import com.yulong.chatagent.access.RequireRoleInterceptor;
import com.yulong.chatagent.agent.runtime.contract.IntentBindingStatus;
import com.yulong.chatagent.context.LoginUser;
import com.yulong.chatagent.context.UserContext;
import com.yulong.chatagent.exception.GlobalExceptionHandler;
import com.yulong.chatagent.intent.application.IntentTreeFacadeService;
import com.yulong.chatagent.intent.model.response.RoutePreviewResponse;
import com.yulong.chatagent.ratelimit.entry.EntryRateLimiter;
import com.yulong.chatagent.ratelimit.entry.RateLimitedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Controller-level contract for the route-preview diagnostic.
 *
 * <p>The endpoint is a costed ADMIN API, so authorization and the entry limiter are part of its
 * contract, not incidental wiring. Asserting the annotations exist in source would prove nothing:
 * these run the real {@link RequireRoleInterceptor} against the real handler mapping.</p>
 */
class IntentTreeControllerTest {

    private static final String ROUTE_PREVIEW = "/api/admin/assistant/intent-tree/route-preview";
    private static final String BODY = "{\"taskText\":\"我的采购单到哪了\"}";

    private IntentTreeFacadeService facadeService;
    private EntryRateLimiter entryRateLimiter;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        facadeService = mock(IntentTreeFacadeService.class);
        entryRateLimiter = mock(EntryRateLimiter.class);
        mockMvc = MockMvcBuilders
                .standaloneSetup(new IntentTreeController(facadeService, entryRateLimiter))
                .addInterceptors(new RequireRoleInterceptor())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    void shouldRejectNonAdminBeforeLimiterOrFacadeRuns() throws Exception {
        UserContext.set(LoginUser.builder()
                .userId("user-1")
                .username("Normal User")
                .role("user")
                .build());

        mockMvc.perform(post(ROUTE_PREVIEW)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403))
                .andExpect(jsonPath("$.message").value("Required role: ADMIN"));

        // A rejected caller must not consume limiter budget or reach the costed preview.
        verifyNoInteractions(entryRateLimiter, facadeService);
    }

    @Test
    void shouldCheckTheEntryLimiterBeforeRunningThePreviewForAnAdmin() throws Exception {
        UserContext.set(adminUser());
        when(facadeService.routePreview(any())).thenReturn(new RoutePreviewResponse(
                IntentBindingStatus.MATCHED, "topic-1", "MATCHED_INTENT_NODE", true));

        mockMvc.perform(post(ROUTE_PREVIEW)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.status").value("MATCHED"))
                .andExpect(jsonPath("$.data.nodeId").value("topic-1"))
                .andExpect(jsonPath("$.data.reasonCode").value("MATCHED_INTENT_NODE"))
                .andExpect(jsonPath("$.data.treeRoutable").value(true));

        verify(entryRateLimiter).checkAllowed(any());
        verify(facadeService).routePreview(any());
    }

    @Test
    void shouldNotRunThePreviewWhenTheEntryLimiterRejectsTheRequest() throws Exception {
        UserContext.set(adminUser());
        doThrow(new RateLimitedException()).when(entryRateLimiter).checkAllowed(any());

        mockMvc.perform(post(ROUTE_PREVIEW)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isTooManyRequests());

        verifyNoInteractions(facadeService);
    }

    private static LoginUser adminUser() {
        return LoginUser.builder()
                .userId("admin-1")
                .username("Admin")
                .role("admin")
                .build();
    }
}
