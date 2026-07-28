package com.yulong.chatagent.admin.controller;

import com.yulong.chatagent.access.RequireRole;
import com.yulong.chatagent.access.UserRole;
import com.yulong.chatagent.admin.application.AssistantToolCapabilityFacadeService;
import com.yulong.chatagent.admin.model.vo.ToolCapabilityVO;
import com.yulong.chatagent.model.common.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Administrator view of the internal assistant's currently callable optional tools. */
@RestController
@RequestMapping("/api/admin/assistant")
@RequiredArgsConstructor
@RequireRole(UserRole.ADMIN)
public class AssistantToolCapabilityController {

    private final AssistantToolCapabilityFacadeService facadeService;

    @GetMapping("/tool-capabilities")
    public ApiResponse<List<ToolCapabilityVO>> getToolCapabilities() {
        return ApiResponse.success(facadeService.getOptionalCapabilities());
    }
}
