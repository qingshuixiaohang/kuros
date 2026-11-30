package com.kuros.kurosbackend.search.cdc;

import cn.dev33.satoken.stp.StpUtil;
import com.kuros.kurosbackend.shared.api.ApiResponse;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * CDC 索引失败任务管理端点（Issue #208）：查询待重放列表、按 postId 触发重放。
 *
 * <p>落在 {@code /api/v1/admin/search/**} 复用 backend 既有的 {@code checkRole("ADMIN")} 门与 CSRF 约定
 * （同 {@code AdminSearchController}），无需新扩鉴权——失败重放是运维操作，仅管理员可触发。
 *
 * <p>重放语义由 {@link PostCdcFailureService#replay} 保证：按**当前数据库状态**重新索引该帖，
 * 数据库中不存在的文档从搜索索引移除，重放幂等。
 */
@RestController
@RequestMapping("/api/v1/admin/search/cdc-failures")
public class PostCdcFailureController {

    private final PostCdcFailureService failureService;

    public PostCdcFailureController(PostCdcFailureService failureService) {
        this.failureService = failureService;
    }

    /** 查询待重放（PAUSED）的失败任务列表。 */
    @GetMapping
    public ApiResponse<List<PostCdcFailureService.Failure>> list() {
        StpUtil.checkRole("ADMIN");
        return new ApiResponse<>(failureService.pendingFailures(), null);
    }

    /** 按 postId 触发重放：按当前 DB 状态修正索引，成功后该任务置为已解决。 */
    @PostMapping("/{postId}/replay")
    public ApiResponse<Void> replay(@PathVariable String postId) {
        StpUtil.checkRole("ADMIN");
        failureService.replay(postId);
        return new ApiResponse<>(null, null);
    }
}
