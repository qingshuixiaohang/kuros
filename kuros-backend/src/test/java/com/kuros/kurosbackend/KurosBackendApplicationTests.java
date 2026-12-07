package com.kuros.kurosbackend;

import cn.dev33.satoken.stp.StpUtil;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.mock.web.MockMultipartFile;
import com.kuros.kurosbackend.media.storage.MediaAssetService;
// Testcontainers 2.x 中 GenericContainer 仍在 org.testcontainers.containers 包（已用 jar tf 核实 2.0.5 实际结构，
// 官方迁移说明只适用于部分模块专属容器类）
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.UUID;

import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.cookie;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 后端集成测试（SaToken + Redis 版本）。
 *
 * split-06 起认证端点（/api/v1/auth/**）已迁至 kuros-user：
 * - 本测试不再走 HTTP 登录，改用"直建会话"helper（StpUtil.createLoginSession 写共享 Redis）
 * - 登录链路的完整验收（验证码→登录→会话写共享 Redis→/me）在 kuros-user 的
 *   AuthLoginIntegrationTest 里用 Testcontainers MySQL + Redis 覆盖
 * - CSRF 令牌 fixture 从 GET /api/v1/auth/csrf 改为公开帖子列表 GET（backend 侧该端点已 404）
 *
 * split-07 起用户域数据迁出本库（V10 DROP users 等表），本测试相应调整：
 * - login helper 不再建用户行：会话主键改为手机号派生的确定性 UUID
 * - 作者相关断言从真实昵称改为占位作者"未知漂泊者"（authorId 保留，见 CommunityPostService.toAuthor）
 * - 用户资料/个人中心端点整端降级为 503（split-08 Feign 回填后恢复）
 * - 关注端点迁至 kuros-user：本测试改为断言"直连 404"
 *
 * split-08 起 backend 经 OpenFeign 从 kuros-user 回填用户域，本测试相应恢复：
 * - 新增 UserDirectoryStub（JDK HttpServer 桩），经 @DynamicPropertySource 注入 app.feign.kuros-user.url 直连（免起 Nacos）
 * - 种子作者（...0001~...0004）断言恢复真实昵称；桩中不存在的作者（如 login 派生 UUID）回退占位"用户"
 * - 资料页/个人中心从 503 恢复为 200 组合视图；新增"桩置为不健康"的降级用例（列表占位、资料页 503）
 *
 * 与之前版本的核心区别：
 * - 使用 Testcontainers 启动真实 Redis 容器（替代原来的纯 H2 内存测试）
 * - CSRF 不再用 Spring Security 的 csrf() post-processor，改为手动设置双重提交 Cookie + Header
 */
@Tag("integration")
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Testcontainers
class KurosBackendApplicationTests {

    // Testcontainers Redis：每个测试类共享一个容器，@BeforeEach 清空数据保证测试隔离
    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    // kuros-user 内部 API 桩（split-08）：Feign 经 url 属性直连它，免起 Nacos（秒级）。
    // static 字段在类加载时即启动 HttpServer，@DynamicPropertySource 注入其端口时端口已就绪。
    static final UserDirectoryStub userDirectory = new UserDirectoryStub();

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        // 唯一 H2 库名：库生命周期与本类 context 对齐（详见 TestDatabases 注释）
        registry.add("spring.datasource.url", () -> TestDatabases.h2Url("main"));
        // Feign 直连桩地址：url 非空时绕过 Nacos/LoadBalancer（真实 lb 链路另由 NacosFeignIntegrationTest 覆盖）
        registry.add("app.feign.kuros-user.url", userDirectory::baseUrl);
        // sec-01 A2 漏洞修复：内部共享密钥。与桩的期望值同源（UserDirectoryStub 默认
        // 期望 "test-internal-token"），InternalTokenRequestInterceptor 会把它注入
        // X-Internal-Token 头。两侧不配 → 请求 401 → 下面所有 Feign 回填用例红，
        // 这正是"漏配密钥时内部链路显式断开"的验收。
        registry.add("app.internal.token", () -> "test-internal-token");
    }

    // 测试用固定 CSRF Token：CsrfInterceptor 只校验 cookie == header，不校验服务端存储
    private static final String CSRF_TOKEN = "test-csrf-token";
    private static final Cookie CSRF_COOKIE = new Cookie("XSRF-TOKEN", CSRF_TOKEN);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MediaAssetService imageStorageService;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    @BeforeEach
    void flushRedis() {
        // 每个测试前清空 Redis，保证测试隔离（H2 已经是内存模式，每次上下文重建时自动清空）
        Objects.requireNonNull(redisTemplate.getConnectionFactory()).getConnection().serverCommands().flushDb();
        // 复位桩健康：降级用例会临时置 false，必须每用例前恢复，避免污染后续用例
        userDirectory.setHealthy(true);
    }

    @AfterAll
    static void closeStub() {
        // 关闭桩 HttpServer + 其 executor 线程，避免残留线程阻止 Surefire fork JVM 退出
        userDirectory.close();
    }

    @Test
    void 健康检查只返回服务状态而不暴露敏感详情() throws Exception {
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"))
                .andExpect(jsonPath("$.components").doesNotExist());
    }

    @Test
    void 指标采集端点匿名可达否则Prometheus采不动() throws Exception {
        // 审计 M11：本服务 expose 了 health,info,metrics,prometheus，但采集器不带会话 Cookie。
        // 此前白名单只放行 health，/actuator/prometheus 要登录才能采，指标实际采不动。
        //
        // 实测结论（2026-10-12）：把白名单里的 /actuator/prometheus 条目删掉后本用例仍然绿，
        // 说明 actuator 端点根本不经过 SaToken 的 MVC 拦截器（Spring Boot 的 actuator 由
        // WebEndpointServletHandlerMapping 处理，与 WebMvcConfigurer 注册的拦截器链不是
        // 同一条）。因此这条白名单条目对 /actuator/** 无效——本用例断言的是"端点本身
        // 匿名可达"这个对外契约，它由 actuator 自身的安全模型决定，而非 SaToken 白名单。
        mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("jvm_memory_used_bytes")));
    }

    @Test
    void 受登录保护的API路径无会话时必须401() throws Exception {
        // 拦截链生效的对照证据：同一套拦截器对 /api/** 是真实生效的
        // （SaTokenConfigure 的白名单对该前缀有意义），与上一个用例的 actuator 行为
        // 形成对照——证明"删掉白名单条目测试仍绿"不是因为拦截器没工作，
        // 而是因为 actuator 不走这条拦截器链。
        mockMvc.perform(post("/api/v1/posts")
                        .contentType(APPLICATION_JSON)
                        .content("{\"type\":\"GUIDE\",\"category\":\"配队攻略\",\"title\":\"游客帖子\","
                                + "\"content\":\"不应该发布\",\"tags\":[\"测试\"]}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void 游客可以按分类分页浏览已发布帖子() throws Exception {
        mockMvc.perform(get("/api/v1/posts")
                        .param("category", "配队攻略")
                        .param("page", "1")
                        .param("pageSize", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(1)))
                .andExpect(jsonPath("$.data[0].title").value("长离焚火队：从零到毕业的配队思路"))
                .andExpect(jsonPath("$.meta.page").value(1))
                .andExpect(jsonPath("$.meta.pageSize").value(10));
    }

    @Test
    void 游客可以查看已发布帖子详情() throws Exception {
        mockMvc.perform(get("/api/v1/posts/10000000-0000-0000-0000-000000000001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.title").value("长离焚火队：从零到毕业的配队思路"))
                .andExpect(jsonPath("$.data.content").isNotEmpty())
                .andExpect(jsonPath("$.data.author.nickname").value("潮声档案员"));
    }

    @Test
    void 游客可以按定位和关键词分页浏览已启用角色() throws Exception {
        mockMvc.perform(get("/api/v1/characters")
                        .param("role", "输出")
                        .param("keyword", "奥古斯都")
                        .param("page", "1")
                        .param("pageSize", "12"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(1)))
                .andExpect(jsonPath("$.data[0].slug").value("augustus"))
                .andExpect(jsonPath("$.data[0].name").value("奥古斯都"))
                .andExpect(jsonPath("$.data[0].weaponType").isNotEmpty())
                .andExpect(jsonPath("$.meta.totalItems").value(1));
    }

    @Test
    void 角色列表支持稳定排序分页并限制每页大小() throws Exception {
        mockMvc.perform(get("/api/v1/characters")
                        .param("page", "2")
                        .param("pageSize", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(1)))
                .andExpect(jsonPath("$.data[0].slug").value("augustus"))
                .andExpect(jsonPath("$.meta.page").value(2))
                .andExpect(jsonPath("$.meta.pageSize").value(1))
                .andExpect(jsonPath("$.meta.totalPages").value(11));

        mockMvc.perform(get("/api/v1/characters").param("pageSize", "200"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.pageSize").value(50));
    }

    @Test
    void 请求参数类型错误返回统一请求错误信封() throws Exception {
        mockMvc.perform(get("/api/v1/characters").param("rarity", "not-a-number"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.message").value("请求参数不正确"))
                .andExpect(jsonPath("$.fieldErrors").doesNotExist());
    }

    @Test
    void 游客查看不存在或未启用角色返回角色未找到() throws Exception {
        mockMvc.perform(get("/api/v1/characters/not-found"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CHARACTER_NOT_FOUND"));

        mockMvc.perform(get("/api/v1/characters/disabled-character"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CHARACTER_NOT_FOUND"));
    }

    @Test
    void 游客可以按属性武器稀有度筛选已启用角色() throws Exception {
        mockMvc.perform(get("/api/v1/characters").param("attribute", "湮灭"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(2)))
                .andExpect(jsonPath("$.data[0].slug").value("augustus"))
                .andExpect(jsonPath("$.data[1].slug").value("yangyang-xuanling"));

        mockMvc.perform(get("/api/v1/characters").param("weapon", "音感仪"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.totalItems").value(4))
                .andExpect(jsonPath("$.data[0].slug").value("shorekeeper"));

        // 唯一的 4 星角色未启用，启用过滤优先生效，不应出现在游客结果里
        mockMvc.perform(get("/api/v1/characters").param("rarity", "4"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.totalItems").value(0));
    }

    @Test
    void 公开查询不会暴露已删除帖子() throws Exception {
        mockMvc.perform(get("/api/v1/posts/10000000-0000-0000-0000-000000000099"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("POST_NOT_FOUND"));
    }

    @Test
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.BEFORE_METHOD)
    void 评论列表支持最新排序分页并保留删除占位() throws Exception {
        mockMvc.perform(get("/api/v1/posts/10000000-0000-0000-0000-000000000001/comments")
                        .param("sort", "latest")
                        .param("page", "1")
                        .param("pageSize", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(2)))
                .andExpect(jsonPath("$.data[0].content").value("该评论已删除"))
                .andExpect(jsonPath("$.data[0].deleted").value(true))
                .andExpect(jsonPath("$.data[1].id").value("30000000-0000-0000-0000-000000000003"))
                .andExpect(jsonPath("$.meta.page").value(1))
                .andExpect(jsonPath("$.meta.pageSize").value(2))
                .andExpect(jsonPath("$.meta.totalItems").value(4));
    }

    @Test
    void 评论列表支持按热度排序() throws Exception {
        mockMvc.perform(get("/api/v1/posts/10000000-0000-0000-0000-000000000001/comments")
                        .param("sort", "hot")
                        .param("pageSize", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value("30000000-0000-0000-0000-000000000001"))
                .andExpect(jsonPath("$.data[1].id").value("30000000-0000-0000-0000-000000000002"));
    }

    @Test
    void 游客发表评论返回未授权() throws Exception {
        mockMvc.perform(post("/api/v1/posts/10000000-0000-0000-0000-000000000001/comments")
                        .contentType(APPLICATION_JSON)
                        .content("{\"content\":\"游客评论\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    @DirtiesContext(methodMode = DirtiesContext.MethodMode.BEFORE_METHOD)
    void 浏览器先获取Csrf令牌后可以发表评论() throws Exception {
        Cookie sessionCookie = login("13800000018");
        // 令牌来源从 GET /api/v1/auth/csrf 改为公开帖子列表 GET：
        // split-06 起认证端点已迁至 kuros-user，backend 侧该路径无 handler（404）；
        // 浏览器真实链路里任意 GET 都会被 CsrfInterceptor 种下 XSRF-TOKEN Cookie，行为等价
        var csrfResponse = mockMvc.perform(get("/api/v1/posts").cookie(sessionCookie))
                .andExpect(status().isOk())
                .andExpect(cookie().exists("XSRF-TOKEN"))
                .andReturn();
        Cookie csrfCookie = csrfResponse.getResponse().getCookie("XSRF-TOKEN");

        mockMvc.perform(post("/api/v1/posts/10000000-0000-0000-0000-000000000001/comments")
                        .cookie(sessionCookie, csrfCookie)
                        .header("X-XSRF-TOKEN", csrfCookie.getValue())
                        .contentType(APPLICATION_JSON)
                        .content("{\"content\":\"浏览器令牌链路正常。\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content").value("浏览器令牌链路正常。"));
    }

    @Test
    void 认证端点已迁出本服务直连返回404() throws Exception {
        // split-06 验收编码化：/api/v1/auth/** 迁至 kuros-user 后，backend 直连必须 404。
        // 拦截器链刻意放行该前缀（SaToken notMatch + CSRF exclude），请求落到"无 handler"
        // 才得到 404；若放行条目被当作死配置删除，这里会先吃到 401/403 而红
        mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(APPLICATION_JSON)
                        .content("{\"phone\":\"13800000001\",\"code\":\"123456\"}"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/api/v1/auth/me"))
                .andExpect(status().isNotFound());
    }

    @Test
    void 用户资料经Feign回填真实昵称而按作者查帖照常可用() throws Exception {
        String userId = "10000000-0000-0000-0000-000000000001";

        // split-08：资料页经 Feign 从 kuros-user 取用户字段（潮声档案员），postCount/likeCount 本地聚合
        mockMvc.perform(get("/api/v1/users/" + userId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.nickname").value("潮声档案员"))
                .andExpect(jsonPath("$.data.postCount").value(1))
                .andExpect(jsonPath("$.data.likeCount").value(3700));

        // 按作者查帖：帖子本库自持，作者昵称经 Feign 批量回填为真实昵称
        mockMvc.perform(get("/api/v1/users/" + userId + "/posts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data", hasSize(1)))
                .andExpect(jsonPath("$.data[0].title").value("长离焚火队：从零到毕业的配队思路"))
                .andExpect(jsonPath("$.data[0].author.nickname").value("潮声档案员"))
                .andExpect(jsonPath("$.data[0].author.id").value(userId))
                .andExpect(jsonPath("$.meta.totalItems").value(1));
    }

    @Test
    void 个人中心经Feign回填返回跨服务组合聚合() throws Exception {
        // 直接以种子用户 ...0001 建会话（不走 login(phone) 的派生 UUID）：
        // 这样 findOwn 的用户资料能命中桩、且其本地帖子/统计非空，可断言"用户域经 Feign + 内容域本地"的完整组合
        String userId = "10000000-0000-0000-0000-000000000001";
        Cookie sessionCookie = sessionCookie(userId);

        mockMvc.perform(get("/api/v1/users/me/profile").cookie(sessionCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.profile.nickname").value("潮声档案员"))
                .andExpect(jsonPath("$.data.stats.postCount").value(1))
                .andExpect(jsonPath("$.data.stats.likeCount").value(3700))
                .andExpect(jsonPath("$.data.posts.items", hasSize(1)))
                // following/fans 来自桩（...0002 / ...0003），postCount/likeCount 由本地聚合补全
                .andExpect(jsonPath("$.data.following.items[0].nickname").value("无音区夜行者"))
                .andExpect(jsonPath("$.data.following.items[0].likeCount").value(5100))
                .andExpect(jsonPath("$.data.fans.items[0].nickname").value("今汐的留声机"));
    }

    @Test
    void kurosUser不可用时帖子列表降级为占位作者而不500() throws Exception {
        userDirectory.setHealthy(false);
        try {
            // 工单 #3：用户域不可用时列表照常 200，作者回退中性占位"用户"、保留 id（前端关注按钮仍可定位）
            mockMvc.perform(get("/api/v1/posts").param("category", "配队攻略"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data", hasSize(1)))
                    .andExpect(jsonPath("$.data[0].author.nickname").value("用户"))
                    .andExpect(jsonPath("$.data[0].author.id").value("10000000-0000-0000-0000-000000000001"));
        } finally {
            userDirectory.setHealthy(true);
        }
    }

    @Test
    void kurosUser不可用时资料页降级为503() throws Exception {
        userDirectory.setHealthy(false);
        try {
            // 资料页强依赖用户资料：Feign 失败 → 503（区别于列表的占位降级），语义是"能力暂不可用"而非"用户不存在"
            mockMvc.perform(get("/api/v1/users/10000000-0000-0000-0000-000000000001"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"));
        } finally {
            userDirectory.setHealthy(true);
        }
    }

    // 切片 #11（互动写路径异步化）：本套件在 test profile 下 app.interaction.async.enabled=false，
    // 写路径经 Noop 发布器走「同步降级落库」，读路径改为 Redis 优先（每用例 @BeforeEach flushDb 冷启动，
    // miss 回源 DB 冗余列并回填）。同步降级下 Redis 实时值与 DB 逐步对齐，故下列「精确计数」断言
    // （3700→3701、重复仍 3701、取消回 3700）依旧成立——它们现在验证的是「Redis 读源 + 降级落库 + 幂等」。
    // 真正的异步链路（发消息→顺序消费→DB 最终一致）由 InteractionAsyncIntegrationTest（无 broker）
    // 与 InteractionRocketMQIntegrationTest（真实 broker，gated 交 CI）覆盖。
    @Test
    @DirtiesContext
    void 登录用户点赞和取消点赞帖子且重复操作幂等() throws Exception {
        Cookie sessionCookie = login("13800000008");
        String interactionPath = "/api/v1/posts/10000000-0000-0000-0000-000000000001/interactions";

        mockMvc.perform(get(interactionPath).cookie(sessionCookie))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.liked").value(false))
                .andExpect(jsonPath("$.data.likeCount").value(3700));

        mockMvc.perform(post(interactionPath + "/like").cookie(sessionCookie).cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.liked").value(true))
                .andExpect(jsonPath("$.data.likeCount").value(3701));

        mockMvc.perform(post(interactionPath + "/like").cookie(sessionCookie).cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.liked").value(true))
                .andExpect(jsonPath("$.data.likeCount").value(3701));

        mockMvc.perform(delete(interactionPath + "/like").cookie(sessionCookie).cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.liked").value(false))
                .andExpect(jsonPath("$.data.likeCount").value(3700));
    }

    @Test
    @DirtiesContext
    void 登录用户收藏和取消收藏帖子且重复操作幂等() throws Exception {
        Cookie sessionCookie = login("13800000008");
        String interactionPath = "/api/v1/posts/10000000-0000-0000-0000-000000000001/interactions";

        mockMvc.perform(post(interactionPath + "/favorite").cookie(sessionCookie).cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.favorited").value(true))
                .andExpect(jsonPath("$.data.favoriteCount").value(1201));

        mockMvc.perform(post(interactionPath + "/favorite").cookie(sessionCookie).cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.favorited").value(true))
                .andExpect(jsonPath("$.data.favoriteCount").value(1201));

        mockMvc.perform(delete(interactionPath + "/favorite").cookie(sessionCookie).cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.favorited").value(false))
                .andExpect(jsonPath("$.data.favoriteCount").value(1200));
    }

    @Test
    void 游客查看互动快照返回计数但不带个人赞藏状态() throws Exception {
        // 切片 #11：GET interactions 是公开端点（未登录 → userId=null）。
        // 计数走 Redis 优先读源（flushDb 后 miss → 回源 DB 冗余列 like_count=3700/favorite_count=1200 并回填），
        // liked/favorited 因无用户身份恒为 false——游客看得到热度，不带个人状态。
        mockMvc.perform(get("/api/v1/posts/10000000-0000-0000-0000-000000000001/interactions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.liked").value(false))
                .andExpect(jsonPath("$.data.favorited").value(false))
                .andExpect(jsonPath("$.data.likeCount").value(3700))
                .andExpect(jsonPath("$.data.favoriteCount").value(1200));
    }

    @Test
    void 关注端点已迁出本服务直连返回404() throws Exception {
        // split-07 验收编码化：关注端点迁至 kuros-user 后，backend 直连必须 404。
        // 与 auth 前缀不同，该路径未被拦截器放行——所以必须携带会话（否则先吃 401），
        // 走完鉴权（POST/DELETE 再经 CSRF）后落到"无 handler"才是 404；
        // 行为验收（幂等/并发防重复）由 kuros-user 的 UserFollowIntegrationTest 覆盖。
        Cookie sessionCookie = login("13800000008");
        String followPath = "/api/v1/users/10000000-0000-0000-0000-000000000002/follow";

        mockMvc.perform(get(followPath).cookie(sessionCookie))
                .andExpect(status().isNotFound());
        mockMvc.perform(post(followPath).cookie(sessionCookie).cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isNotFound());
        mockMvc.perform(delete(followPath).cookie(sessionCookie).cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isNotFound());
    }

    @Test
    @DirtiesContext
    void 新帖发表顶层评论后详情评论数从零变一() throws Exception {
        Cookie sessionCookie = login("13800000008");
        var created = mockMvc.perform(post("/api/v1/posts")
                        .cookie(sessionCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("""
                                {"type":"GUIDE","category":"配队攻略","title":"评论计数测试","content":"攻略正文"}
                                """))
                .andExpect(status().isCreated())
                .andReturn();
        String postId = com.jayway.jsonpath.JsonPath.read(created.getResponse().getContentAsString(), "$.data.id");
        String postPath = "/api/v1/posts/" + postId;

        mockMvc.perform(get(postPath))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.commentCount").value(0));

        mockMvc.perform(post(postPath + "/comments")
                        .cookie(sessionCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"content\":\"这篇攻略很有帮助。\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content").value("这篇攻略很有帮助。"));

        mockMvc.perform(get(postPath))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.commentCount").value(1));
    }

    @Test
    @DirtiesContext
    void 登录用户可以发表评论但不能创建二级回复() throws Exception {
        Cookie sessionCookie = login("13800000008");
        String commentsPath = "/api/v1/posts/10000000-0000-0000-0000-000000000001/comments";

        mockMvc.perform(post(commentsPath)
                        .cookie(sessionCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"content\":\"实战里这套循环很好上手。\",\"parentId\":\"30000000-0000-0000-0000-000000000001\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.parentId").value("30000000-0000-0000-0000-000000000001"))
                .andExpect(jsonPath("$.data.author.nickname").value("用户"));

        mockMvc.perform(post(commentsPath)
                        .cookie(sessionCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"content\":\"不允许继续嵌套。\",\"parentId\":\"30000000-0000-0000-0000-000000000002\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("COMMENT_NESTING_NOT_ALLOWED"));
    }

    @Test
    void 历史帖子评论数按未删除的评论和回复回填() throws Exception {
        // The historical fixture contains two top-level comments, one reply, and one deleted placeholder.
        mockMvc.perform(get("/api/v1/posts/10000000-0000-0000-0000-000000000001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.commentCount").value(3));
        mockMvc.perform(get("/api/v1/posts/10000000-0000-0000-0000-000000000002"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.commentCount").value(0));
    }

    @Test
    @DirtiesContext
    void 仅帖主可删除其帖子下的评论且占位不计数() throws Exception {
        Cookie ownerCookie = sessionCookie("10000000-0000-0000-0000-000000000001");
        Cookie commenterCookie = login("13800000009");
        String commentsPath = "/api/v1/posts/10000000-0000-0000-0000-000000000001/comments";
        String postPath = "/api/v1/posts/10000000-0000-0000-0000-000000000001";
        int baseline = com.jayway.jsonpath.JsonPath.read(mockMvc.perform(get(postPath))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.commentCount");
        String commentId = publishComment(commentsPath, commenterCookie, null);
        String replyId = publishComment(commentsPath, commenterCookie, commentId);
        mockMvc.perform(get(postPath)).andExpect(jsonPath("$.data.commentCount").value(baseline + 2));

        mockMvc.perform(delete(commentsPath + "/" + commentId)
                        .cookie(commenterCookie, CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isForbidden());
        mockMvc.perform(get(postPath)).andExpect(jsonPath("$.data.commentCount").value(baseline + 2));

        for (int attempt = 0; attempt < 2; attempt++) {
            mockMvc.perform(delete(commentsPath + "/" + commentId)
                            .cookie(ownerCookie, CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                    .andExpect(status().isNoContent());
            mockMvc.perform(get(postPath)).andExpect(jsonPath("$.data.commentCount").value(baseline + 1));
        }
        mockMvc.perform(get(commentsPath).param("pageSize", "50"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.id == '" + commentId + "')].content").value("该评论已删除"))
                .andExpect(jsonPath("$.data[?(@.id == '" + commentId + "')].deleted").value(true))
                .andExpect(jsonPath("$.data[?(@.id == '" + replyId + "')].deleted").value(false));

        String otherPostComments = "/api/v1/posts/10000000-0000-0000-0000-000000000002/comments";
        String otherPostCommentId = publishComment(otherPostComments, commenterCookie, null);
        mockMvc.perform(delete(otherPostComments + "/" + otherPostCommentId)
                        .cookie(ownerCookie, CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isForbidden());
        mockMvc.perform(delete(commentsPath + "/" + otherPostCommentId)
                        .cookie(ownerCookie, CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isNotFound());

        mockMvc.perform(delete(commentsPath + "/" + replyId)
                        .cookie(ownerCookie, CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isNoContent());
        mockMvc.perform(get(postPath)).andExpect(jsonPath("$.data.commentCount").value(baseline));
    }

    @Test
    @DirtiesContext
    void 管理员审核删除评论时只扣一次评论数() throws Exception {
        String postPath = "/api/v1/posts/10000000-0000-0000-0000-000000000001";
        Cookie reporter = login("13800000010");
        Cookie owner = sessionCookie("10000000-0000-0000-0000-000000000001");
        Cookie admin = loginAsAdmin("13800000001");
        int baseline = com.jayway.jsonpath.JsonPath.read(mockMvc.perform(get(postPath))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.commentCount");
        for (boolean deletedByOwner : new boolean[]{false, true}) {
            String commentId = publishComment(postPath + "/comments", reporter, null);
            var report = mockMvc.perform(post("/api/v1/reports/COMMENT/" + commentId)
                            .cookie(reporter, CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                            .contentType(APPLICATION_JSON).content("{\"reason\":\"SPAM\"}"))
                    .andExpect(status().isCreated()).andReturn();
            String reportId = com.jayway.jsonpath.JsonPath.read(report.getResponse().getContentAsString(), "$.data.id");
            if (deletedByOwner) {
                mockMvc.perform(delete(postPath + "/comments/" + commentId)
                                .cookie(owner, CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                        .andExpect(status().isNoContent());
            }
            mockMvc.perform(post("/api/v1/admin/reports/" + reportId + "/handle")
                            .cookie(admin, CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                            .contentType(APPLICATION_JSON).content("{\"action\":\"CONFIRM\"}"))
                    .andExpect(status().isOk());
            mockMvc.perform(get(postPath)).andExpect(jsonPath("$.data.commentCount").value(baseline));
        }
    }

    private String publishComment(String commentsPath, Cookie user, String parentId) throws Exception {
        String body = parentId == null ? "{\"content\":\"实战评论\"}"
                : "{\"content\":\"实战回复\",\"parentId\":\"" + parentId + "\"}";
        var created = mockMvc.perform(post(commentsPath)
                        .cookie(user, CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn();
        return com.jayway.jsonpath.JsonPath.read(created.getResponse().getContentAsString(), "$.data.id");
    }

    @Test
    void 删除不存在的评论返回评论不存在() throws Exception {
        Cookie sessionCookie = login("13800000018");
        mockMvc.perform(delete("/api/v1/posts/10000000-0000-0000-0000-000000000001/comments/"
                        + "30000000-0000-0000-0000-000000000099")
                        .cookie(sessionCookie)
                        .cookie(CSRF_COOKIE)
                        .header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("COMMENT_NOT_FOUND"))
                .andExpect(jsonPath("$.message").value("评论不存在"));
    }

    @Test
    void 畸形JSON返回统一请求错误信封() throws Exception {
        Cookie sessionCookie = login("13800000018");
        mockMvc.perform(post("/api/v1/posts/10000000-0000-0000-0000-000000000001/comments")
                        .cookie(sessionCookie)
                        .cookie(CSRF_COOKIE)
                        .header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"))
                .andExpect(jsonPath("$.message").value("请求体格式不正确"))
                .andExpect(jsonPath("$.fieldErrors").doesNotExist());
    }

    @Test
    void 游客不能发布帖子() throws Exception {
        mockMvc.perform(post("/api/v1/posts")
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"type\":\"GUIDE\",\"category\":\"配队攻略\",\"title\":\"游客帖子\",\"content\":\"不应该发布\",\"tags\":[\"测试\"]}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    @DirtiesContext
    void 登录用户发布帖子后可以在公开列表查看且作者绑定当前用户() throws Exception {
        Cookie sessionCookie = login("13800000008");

        var created = mockMvc.perform(post("/api/v1/posts")
                        .cookie(sessionCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"type\":\"GUIDE\",\"category\":\"配队攻略\",\"title\":\"长离实战循环记录\",\"content\":\"循环内容\",\"tags\":[\"长离\",\"实战\"]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.type").value("GUIDE"))
                .andExpect(jsonPath("$.data.author.nickname").value("用户"))
                .andExpect(jsonPath("$.data.author.id").value(testUserId("13800000008")))
                .andExpect(jsonPath("$.data.likeCount").value(0))
                .andExpect(jsonPath("$.data.favoriteCount").value(0))
                .andReturn();

        String responseBody = created.getResponse().getContentAsString();
        int idStart = responseBody.indexOf("\"id\":\"") + 6;
        String postId = responseBody.substring(idStart, responseBody.indexOf('"', idStart));
        mockMvc.perform(get("/api/v1/posts/" + postId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.title").value("长离实战循环记录"))
                .andExpect(jsonPath("$.data.author.nickname").value("用户"))
                .andExpect(jsonPath("$.data.author.id").value(testUserId("13800000008")));
    }

    @Test
    @DirtiesContext
    void 发布帖子可以绑定上传图片并按顺序返回媒体列表() throws Exception {
        Cookie sessionCookie = login("13800000028");
        String firstAssetId = uploadImageAndReadAssetId(sessionCookie, "first.png");
        String secondAssetId = uploadImageAndReadAssetId(sessionCookie, "second.png");

        var created = mockMvc.perform(post("/api/v1/posts")
                        .cookie(sessionCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"type\":\"GUIDE\",\"category\":\"配队攻略\",\"title\":\"多图实战记录\",\"content\":\"正文\",\"mediaAssetIds\":[\"" + firstAssetId + "\",\"" + secondAssetId + "\"]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.media", hasSize(2)))
                .andExpect(jsonPath("$.data.media[0].id").value(firstAssetId))
                .andExpect(jsonPath("$.data.media[0].sortOrder").value(0))
                .andExpect(jsonPath("$.data.media[0].isCover").value(true))
                .andExpect(jsonPath("$.data.media[1].id").value(secondAssetId))
                .andReturn();

        String postId = readJsonString(created.getResponse().getContentAsString(), "id");
        mockMvc.perform(get("/api/v1/posts/" + postId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.media", hasSize(2)))
                .andExpect(jsonPath("$.data.coverImageUrl").value(org.hamcrest.Matchers.containsString("/media/")));
        mockMvc.perform(get("/api/v1/posts").param("keyword", "多图实战记录"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].media[0].id").value(firstAssetId));
    }

    @Test
    @DirtiesContext
    void 删除帖子后游客不能继续读取关联图片() throws Exception {
        Cookie owner = login("13800000041");
        var upload = mockMvc.perform(multipart("/api/v1/files/images")
                        .file(new MockMultipartFile("file", "lifecycle.png", "image/png", minimalPng()))
                        .cookie(owner, CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isCreated()).andReturn();
        String body = upload.getResponse().getContentAsString();
        String assetId = readJsonString(body, "assetId");
        String mediaPath = java.net.URI.create(readJsonString(body, "url")).getPath();
        var created = mockMvc.perform(post("/api/v1/posts")
                        .cookie(owner, CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"type\":\"GENERAL\",\"category\":\"同人\",\"title\":\"媒体生命周期\",\"content\":\"正文\",\"mediaAssetIds\":[\"" + assetId + "\"]}"))
                .andExpect(status().isCreated()).andReturn();
        mockMvc.perform(get(mediaPath)).andExpect(status().isOk());
        mockMvc.perform(delete("/api/v1/posts/" + readJsonString(created.getResponse().getContentAsString(), "id"))
                        .cookie(owner, CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isNoContent());
        mockMvc.perform(get(mediaPath)).andExpect(status().isNotFound());
    }

    @Test
    @DirtiesContext
    void 正文图片保持可读但不混入相册且编辑移除后失效() throws Exception {
        Cookie owner = login("13800000042");
        var upload = mockMvc.perform(multipart("/api/v1/files/images")
                        .file(new MockMultipartFile("file", "inline.png", "image/png", minimalPng()))
                        .cookie(owner, CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isCreated()).andReturn();
        String imageUrl = readJsonString(upload.getResponse().getContentAsString(), "url");
        String mediaPath = java.net.URI.create(imageUrl).getPath();
        var created = mockMvc.perform(post("/api/v1/posts")
                        .cookie(owner, CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"type\":\"GUIDE\",\"category\":\"配队攻略\",\"title\":\"正文图\",\"content\":\"![正文图](" + imageUrl + ")\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.media", hasSize(0))).andReturn();
        String postId = readJsonString(created.getResponse().getContentAsString(), "id");
        imageStorageService.cleanupTemporaryAssets(LocalDateTime.now().plusMinutes(1));
        mockMvc.perform(get(mediaPath)).andExpect(status().isOk());
        mockMvc.perform(put("/api/v1/posts/" + postId)
                        .cookie(owner, CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"type\":\"GUIDE\",\"category\":\"配队攻略\",\"title\":\"正文图\",\"content\":\"已移除图片\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(get(mediaPath)).andExpect(status().isNotFound());
    }

    @Test
    @DirtiesContext
    void 历史临时图片仍被已发布正文引用时清理必须保留() throws Exception {
        Cookie owner = login("13800000043");
        var upload = mockMvc.perform(multipart("/api/v1/files/images")
                        .file(new MockMultipartFile("file", "legacy-inline.png", "image/png", minimalPng()))
                        .cookie(owner, CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isCreated()).andReturn();
        String imageUrl = readJsonString(upload.getResponse().getContentAsString(), "url");
        String assetId = readJsonString(upload.getResponse().getContentAsString(), "assetId");
        var created = mockMvc.perform(post("/api/v1/posts")
                        .cookie(owner, CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"type\":\"GUIDE\",\"category\":\"配队攻略\",\"title\":\"历史正文图\",\"content\":\"![正文图](" + imageUrl + ")\"}"))
                .andExpect(status().isCreated()).andReturn();
        String postId = readJsonString(created.getResponse().getContentAsString(), "id");
        // Reproduce metadata written before inline images had explicit associations.
        jdbcTemplate.update("delete from post_media where post_id = ?", postId);
        jdbcTemplate.update("update media_assets set status = 'TEMPORARY' where id = ?", assetId);
        imageStorageService.cleanupTemporaryAssets(LocalDateTime.now().plusMinutes(1));
        mockMvc.perform(get(java.net.URI.create(imageUrl).getPath())).andExpect(status().isOk());
    }

    @Test
    @DirtiesContext
    void 帖子媒体只能由上传者绑定且更新时可以调整顺序() throws Exception {
        Cookie ownerCookie = login("13800000029");
        String firstAssetId = uploadImageAndReadAssetId(ownerCookie, "owned.png");
        Cookie otherCookie = login("13800000030");

        mockMvc.perform(post("/api/v1/posts")
                        .cookie(otherCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"type\":\"GUIDE\",\"category\":\"配队攻略\",\"title\":\"越权媒体\",\"content\":\"正文\",\"mediaAssetIds\":[\"" + firstAssetId + "\"]}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        var created = mockMvc.perform(post("/api/v1/posts")
                        .cookie(ownerCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"type\":\"GUIDE\",\"category\":\"配队攻略\",\"title\":\"可编辑多图\",\"content\":\"正文\",\"mediaAssetIds\":[\"" + firstAssetId + "\"]}"))
                .andExpect(status().isCreated())
                .andReturn();
        String postId = readJsonString(created.getResponse().getContentAsString(), "id");

        String secondAssetId = uploadImageAndReadAssetId(ownerCookie, "new.png");
        mockMvc.perform(put("/api/v1/posts/" + postId)
                        .cookie(ownerCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"type\":\"GUIDE\",\"category\":\"配队攻略\",\"title\":\"可编辑多图\",\"content\":\"正文\",\"mediaAssetIds\":[\"" + secondAssetId + "\",\"" + firstAssetId + "\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.media[0].id").value(secondAssetId))
                .andExpect(jsonPath("$.data.media[0].isCover").value(true))
                .andExpect(jsonPath("$.data.media[1].id").value(firstAssetId));
    }

    @Test
    void 发布帖子会校验必填字段和内容类型() throws Exception {
        Cookie sessionCookie = login("13800000008");

        mockMvc.perform(post("/api/v1/posts")
                        .cookie(sessionCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"type\":\"GUIDE\",\"category\":\"配队攻略\",\"title\":\" \",\"content\":\"正文\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("POST_TITLE_REQUIRED"));

        mockMvc.perform(post("/api/v1/posts")
                        .cookie(sessionCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"type\":\"UNKNOWN\",\"category\":\"配队攻略\",\"title\":\"测试帖子\",\"content\":\"正文\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("POST_TYPE_INVALID"));
    }

    @Test
    @DirtiesContext
    void 作者可以编辑自己的帖子但其他用户不能操作并且可以软删除() throws Exception {
        Cookie ownerCookie = login("13800000008");
        var created = mockMvc.perform(post("/api/v1/posts")
                        .cookie(ownerCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"type\":\"GUIDE\",\"category\":\"配队攻略\",\"title\":\"待维护的帖子\",\"content\":\"原始正文\",\"tags\":[\"长离\"]}"))
                .andExpect(status().isCreated())
                .andReturn();
        String responseBody = created.getResponse().getContentAsString();
        int idStart = responseBody.indexOf("\"id\":\"") + 6;
        String postId = responseBody.substring(idStart, responseBody.indexOf('"', idStart));
        String path = "/api/v1/posts/" + postId;

        Cookie otherCookie = login("13800000010");
        mockMvc.perform(put(path)
                        .cookie(otherCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"type\":\"GUIDE\",\"category\":\"配队攻略\",\"title\":\"不应被修改\",\"content\":\"正文\"}"))
                .andExpect(status().isForbidden());

        mockMvc.perform(put(path)
                        .cookie(ownerCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"type\":\"GENERAL\",\"category\":\"心得\",\"title\":\"已更新的帖子\",\"content\":\"更新后的正文\",\"tags\":[\"实战\",\"轮切\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.title").value("已更新的帖子"))
                .andExpect(jsonPath("$.data.content").value("更新后的正文"))
                .andExpect(jsonPath("$.data.tags", hasSize(2)));

        mockMvc.perform(delete(path).cookie(ownerCookie).cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isNoContent());
        mockMvc.perform(delete(path).cookie(ownerCookie).cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isNoContent());
        mockMvc.perform(get(path)).andExpect(status().isNotFound());
    }

    @Test
    void 游客不能上传图片且登录用户上传合法图片() throws Exception {
        MockMultipartFile image = new MockMultipartFile("file", "tide.png", "image/png", minimalPng());

        mockMvc.perform(multipart("/api/v1/files/images").file(image))
                .andExpect(status().isUnauthorized());

        Cookie sessionCookie = login("13800000008");
        mockMvc.perform(multipart("/api/v1/files/images")
                        .file(image)
                        .cookie(sessionCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.assetId").isNotEmpty())
                .andExpect(jsonPath("$.data.url").value(org.hamcrest.Matchers.containsString("/media/")))
                .andExpect(jsonPath("$.data.contentType").value("image/png"));
    }

    @Test
    void 上传图片会拒绝仅伪造扩展名和请求类型的文件() throws Exception {
        Cookie sessionCookie = login("13800000008");
        MockMultipartFile fakeImage = new MockMultipartFile("file", "not-really.png", "image/png", new byte[]{1, 2, 3});

        mockMvc.perform(multipart("/api/v1/files/images").file(fakeImage).cookie(sessionCookie).cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IMAGE_CONTENT_INVALID"));
    }

    @Test
    void 上传图片会拒绝非图片类型和超大文件() throws Exception {
        Cookie sessionCookie = login("13800000008");
        MockMultipartFile text = new MockMultipartFile("file", "notes.txt", "text/plain", "not an image".getBytes());
        MockMultipartFile oversized = new MockMultipartFile("file", "large.png", "image/png", new byte[10 * 1024 * 1024 + 1]);

        mockMvc.perform(multipart("/api/v1/files/images").file(text).cookie(sessionCookie).cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IMAGE_TYPE_INVALID"));
        mockMvc.perform(multipart("/api/v1/files/images").file(oversized).cookie(sessionCookie).cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IMAGE_TOO_LARGE"));
    }

    @Test
    @DirtiesContext
    void 登录用户可以删除自己尚未绑定帖子的临时图片但不能删除他人的图片() throws Exception {
        Cookie ownerCookie = login("13800000031");
        String assetId = uploadImageAndReadAssetId(ownerCookie, "temporary.png");
        Cookie otherCookie = login("13800000032");

        mockMvc.perform(delete("/api/v1/files/images/" + assetId)
                        .cookie(otherCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isForbidden());

        mockMvc.perform(delete("/api/v1/files/images/" + assetId)
                        .cookie(ownerCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isNoContent());

        mockMvc.perform(delete("/api/v1/files/images/" + assetId)
                        .cookie(ownerCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isNoContent());
    }

    @Test
    @DirtiesContext
    void 临时图片清理服务会按截止时间清理未绑定资源() throws Exception {
        Cookie ownerCookie = login("13800000033");
        uploadImageAndReadAssetId(ownerCookie, "expired.png");

        org.junit.jupiter.api.Assertions.assertEquals(1, imageStorageService.cleanupTemporaryAssets(LocalDateTime.now().plusMinutes(1)));
    }

    private String uploadImageAndReadAssetId(Cookie sessionCookie, String fileName) throws Exception {
        var result = mockMvc.perform(multipart("/api/v1/files/images")
                        .file(new MockMultipartFile("file", fileName, "image/png", minimalPng()))
                        .cookie(sessionCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN))
                .andExpect(status().isCreated())
                .andReturn();
        return readJsonString(result.getResponse().getContentAsString(), "assetId");
    }

    private byte[] minimalPng() {
        return new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
    }

    private String readJsonString(String body, String field) {
        String marker = "\"" + field + "\":\"";
        int start = body.indexOf(marker) + marker.length();
        return body.substring(start, body.indexOf('"', start));
    }

    @Test
    @DirtiesContext
    void 用户可以举报内容且同一目标不能重复提交待处理举报() throws Exception {
        mockMvc.perform(post("/api/v1/reports/POST/10000000-0000-0000-0000-000000000002")
                        .contentType(APPLICATION_JSON)
                        .content("{\"reason\":\"SPAM\"}"))
                .andExpect(status().isUnauthorized());

        Cookie userCookie = login("13800000008");
        mockMvc.perform(post("/api/v1/reports/POST/10000000-0000-0000-0000-000000000002")
                        .cookie(userCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"reason\":\"SPAM\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.status").value("PENDING"));

        mockMvc.perform(post("/api/v1/reports/POST/10000000-0000-0000-0000-000000000002")
                        .cookie(userCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"reason\":\"ABUSE\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("REPORT_DUPLICATE"));
    }

    @Test
    @DirtiesContext
    void 管理员可以处理举报并处置帖子() throws Exception {
        Cookie userCookie = login("13800000008");
        var created = mockMvc.perform(post("/api/v1/reports/POST/10000000-0000-0000-0000-000000000002")
                        .cookie(userCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"reason\":\"MISINFORMATION\"}"))
                .andExpect(status().isCreated())
                .andReturn();
        String reportBody = created.getResponse().getContentAsString();
        int idStart = reportBody.indexOf("\"id\":\"") + 6;
        String reportId = reportBody.substring(idStart, reportBody.indexOf('"', idStart));

        Cookie normalCookie = login("13800000009");
        mockMvc.perform(get("/api/v1/admin/reports").cookie(normalCookie))
                .andExpect(status().isForbidden());

        Cookie adminCookie = loginAsAdmin("13800000001");
        mockMvc.perform(get("/api/v1/admin/reports").cookie(adminCookie)
                        .param("status", "PENDING"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(reportId));

        mockMvc.perform(post("/api/v1/admin/reports/" + reportId + "/handle")
                        .cookie(adminCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"action\":\"CONFIRM\",\"note\":\"确认内容不实\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CONFIRMED"));

        mockMvc.perform(get("/api/v1/posts/10000000-0000-0000-0000-000000000002"))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/api/v1/admin/reports/" + reportId + "/handle")
                        .cookie(adminCookie)
                        .cookie(CSRF_COOKIE).header("X-XSRF-TOKEN", CSRF_TOKEN)
                        .contentType(APPLICATION_JSON)
                        .content("{\"action\":\"REJECT\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("REPORT_ALREADY_HANDLED"));
    }

    /**
     * 测试用"直建会话"helper（split-06 起认证端点已迁至 kuros-user，本测试不再走 HTTP 登录）。
     *
     * 为什么可以脱离请求上下文直接建会话：
     * StpUtil.createLoginSession 只依赖 config/DAO/EventCenter（1.39.0 源码实证），
     * 不触碰 SaHolder 的请求上下文（那是 login() 写 Cookie 才需要的步骤）。
     * Token 由它写入与生产同一份 Redis，语义等价于真实登录产生的会话，
     * 后续请求携带同名 KUROS_SESSION Cookie 即可通过 SaToken 的 checkLogin。
     *
     * split-07：用户表已迁出本库，不再建用户行——会话主键由手机号派生确定性 UUID
     * （同手机号恒得同 id，多次 login 幂等；测试可用 testUserId() 复算后断言其本人数据）。
     * 不分配 RBAC 角色：普通用户端点只做 checkLogin。
     */
    private Cookie login(String phone) {
        return sessionCookie(testUserId(phone));
    }
    
    /**
     * 管理员会话 helper：split-07 起角色表（sys_role/sys_user_role）已迁出本库，
     * StpInterfaceImpl 改为 Redis-only——角色必须像真实登录那样出现在共享 Redis，
     * 否则 checkRole("ADMIN") 读到空列表导致 403。
     * 真实链路里这步由 kuros-user 的 AuthService.login 完成（key 契约 auth:roles:{userId}），
     * 这里手工写入等价于"登录时已同步"的状态。
     */
    private Cookie loginAsAdmin(String phone) {
        String userId = testUserId(phone);
        redisTemplate.opsForSet().add("auth:roles:" + userId, "ADMIN");
        return sessionCookie(userId);
    }
    
    /**
     * 手机号 → 确定性会话主键（UUID v3）：与真实"一号一账号"等价，且测试可复算；
     * kuros-test: 前缀避免与任何真实 UUID 撞号。
     */
    private String testUserId(String phone) {
        return UUID.nameUUIDFromBytes(("kuros-test:" + phone).getBytes(StandardCharsets.UTF_8)).toString();
    }
    
    private Cookie sessionCookie(String userId) {
        return new Cookie("KUROS_SESSION", StpUtil.createLoginSession(userId));
    }

}
