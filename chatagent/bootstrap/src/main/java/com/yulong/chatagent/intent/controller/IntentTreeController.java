package com.yulong.chatagent.intent.controller;

import com.yulong.chatagent.access.RequireRole;
import com.yulong.chatagent.access.UserRole;
import com.yulong.chatagent.intent.application.IntentTreeFacadeService;
import com.yulong.chatagent.intent.model.request.RoutePreviewRequest;
import com.yulong.chatagent.intent.model.request.SetIntentNodeKnowledgeBasesRequest;
import com.yulong.chatagent.intent.model.request.UpsertIntentNodeRequest;
import com.yulong.chatagent.intent.model.response.CreateIntentNodeResponse;
import com.yulong.chatagent.intent.model.response.GetIntentTreeResponse;
import com.yulong.chatagent.intent.model.response.RoutePreviewResponse;
import com.yulong.chatagent.model.common.ApiResponse;
import com.yulong.chatagent.ratelimit.entry.EntryRateLimiter;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 意图树后台管理入口。
 *
 * <p>这组接口只允许 ADMIN 访问，维护「内部助手」使用的单一当前意图树。
 * 没有草稿或发布版本：每次写入在事务提交后即对下一轮会话生效。</p>
 */
@RestController
@RequestMapping("/api/admin/assistant/intent-tree")
@RequiredArgsConstructor
@RequireRole(UserRole.ADMIN)
public class IntentTreeController {

    private final IntentTreeFacadeService intentTreeFacadeService;
    private final EntryRateLimiter entryRateLimiter;

    /**
     * 返回当前意图树的全部节点。
     */
    @GetMapping
    public ApiResponse<GetIntentTreeResponse> getIntentTree() {
        return ApiResponse.success(intentTreeFacadeService.getIntentTree());
    }

    /**
     * 创建一个当前树节点。
     *
     * <p>节点属于哪一层、能不能挂到指定 parent 下，会在 Facade 层校验：
     * DOMAIN 只能做根节点，CATEGORY 只能挂 DOMAIN，TOPIC 只能挂 CATEGORY。</p>
     */
    @PostMapping("/nodes")
    public ApiResponse<CreateIntentNodeResponse> createIntentNode(@RequestBody UpsertIntentNodeRequest request) {
        return ApiResponse.success(intentTreeFacadeService.createIntentNode(request));
    }

    /**
     * 更新当前树节点。
     *
     * <p>这里允许调整父节点、层级、意图类型、工具/知识库绑定等；
     * 但不能把节点移动到自己的子孙节点下面，否则会形成环。</p>
     */
    @PatchMapping("/nodes/{nodeId}")
    public ApiResponse<Void> updateIntentNode(@PathVariable String nodeId,
                                              @RequestBody UpsertIntentNodeRequest request) {
        intentTreeFacadeService.updateIntentNode(nodeId, request);
        return ApiResponse.success();
    }

    /**
     * 删除当前树节点及其整棵子树。
     *
     * <p>删除父节点时，子节点和相关知识库绑定都会一起清理，
     * 避免留下无法从根节点到达的“孤儿节点”。</p>
     */
    @DeleteMapping("/nodes/{nodeId}")
    public ApiResponse<Void> deleteIntentNode(@PathVariable String nodeId) {
        intentTreeFacadeService.deleteIntentNode(nodeId);
        return ApiResponse.success();
    }

    /**
     * 给 KB 类型的 TOPIC 节点绑定知识库。
     *
     * <p>只有最终叶子节点，也就是 TOPIC + KB，才会真正收敛到知识库范围；
     * DOMAIN/CATEGORY 只是路由分类，不直接绑定检索资源。</p>
     */
    @PutMapping("/nodes/{nodeId}/knowledge-bases")
    public ApiResponse<Void> setIntentNodeKnowledgeBases(@PathVariable String nodeId,
                                                         @RequestBody SetIntentNodeKnowledgeBasesRequest request) {
        intentTreeFacadeService.setIntentNodeKnowledgeBases(nodeId, request);
        return ApiResponse.success();
    }

    /**
     * 只读诊断：在不持久化、不派发工具、不改缓存的前提下，预览一段 bounded task text
     * 的生产路由决策。
     *
     * <p>沿用 controller 级 ADMIN 鉴权与现有入口限流，task text 固定 4,000 字符上限，
     * 并与生产 route 共享 catalog-quality 与 input/output budget。</p>
     */
    @PostMapping("/route-preview")
    public ApiResponse<RoutePreviewResponse> routePreview(@RequestBody RoutePreviewRequest request,
                                                          HttpServletRequest httpRequest) {
        entryRateLimiter.checkAllowed(httpRequest);
        return ApiResponse.success(intentTreeFacadeService.routePreview(request));
    }
}
