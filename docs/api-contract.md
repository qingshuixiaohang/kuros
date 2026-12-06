# 鸣潮社区 API 契约

## 1. 通用约定

- Base URL：`/api/v1`
- 请求和响应：`application/json; charset=UTF-8`
- 成功响应：`{"data": ..., "meta": ...}`
- 分页字段：`page` 从 1 开始，`pageSize` 服务端限制最大值，`totalItems` 和 `totalPages` 由服务端返回。
- 时间统一使用 ISO-8601 的本地日期时间字符串；前端负责展示格式化。
- 认证使用 HttpOnly Cookie `KUROS_SESSION`；跨域请求必须携带凭据。
- 除 GET/HEAD 外的请求必须先获取 CSRF Cookie，并在 `X-XSRF-TOKEN` 请求头中回传。

## 2. 错误响应

```json
{
  "code": "VALIDATION_FAILED",
  "message": "请求参数校验失败",
  "fieldErrors": {
    "phone": "手机号格式不正确"
  }
}
```

`fieldErrors` 只在存在字段级校验结果时返回，普通错误不包含该字段。

稳定通用错误码：

| HTTP | code | 说明 |
| --- | --- | --- |
| 400 | `INVALID_REQUEST` | 请求体无法解析、参数类型错误或缺少参数 |
| 400 | `VALIDATION_FAILED` | 字段校验失败，详细结果在 `fieldErrors` |
| 404 | `NOT_FOUND` | 未匹配路由或框架级静态资源不存在 |
| 405 | `METHOD_NOT_ALLOWED` | 请求方法不受支持 |
| 406 | `NOT_ACCEPTABLE` | 请求的响应类型不受支持 |
| 413 | `UPLOAD_TOO_LARGE` | 上传请求超过容器上限 |
| 415 | `UNSUPPORTED_MEDIA_TYPE` | 请求内容类型不受支持 |
| 500 | `INTERNAL_ERROR` | 未捕获的服务端异常，响应不会包含内部异常信息 |

业务资源不存在使用具体资源码，例如 `POST_NOT_FOUND`、`COMMENT_NOT_FOUND`、`MEDIA_NOT_FOUND`、`REPORT_NOT_FOUND`、`USER_NOT_FOUND`；`NOT_FOUND` 只用于框架级无匹配路由或静态资源。

常用状态码：`400` 请求校验失败，`401` 未登录，`403` 无权限，`404` 资源不存在，`409` 状态冲突，`413` 上传过大，`500` 服务端错误。前端不得依赖 message 判断业务分支，应优先使用 code。

## 3. 认证

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/auth/code` | 请求验证码，开发环境可返回 devCode |
| POST | `/auth/login` | 手机号和验证码登录，写入会话 Cookie |
| GET | `/auth/me` | 获取当前用户，未登录返回 401 |
| GET | `/auth/csrf` | 获取 CSRF Cookie |
| POST | `/auth/logout` | 注销当前会话，成功返回 204 |

## 4. 帖子

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/posts` | 分页查询公开帖子；支持 `page`、`pageSize`、`sort=latest/hot`、`category`、`tag`、`keyword` |
| GET | `/posts/{id}` | 查询公开帖子详情 |
| POST | `/posts` | 登录用户创建并发布帖子，成功返回 201；作者取当前会话 |
| PUT | `/posts/{id}` | 作者编辑自己的帖子及其媒体顺序 |

创建请求：

```json
{
  "type": "GUIDE",
  "category": "配队攻略",
  "title": "长离实战循环记录",
  "excerpt": "可选，缺省时由正文生成",
  "content": "## 先确定循环\n\n正文内容",
  "tags": ["长离", "实战"],
  "mediaAssetIds": ["上传接口返回的资源 ID"]
}
```

`mediaAssetIds` 可选，最多 9 个，数组顺序就是帖子配图顺序，第一张同时作为封面。创建和编辑帖子前，客户端先调用图片上传接口；资源必须属于当前用户，且不能已经绑定其他帖子。编辑时提交完整数组即可完成新增、删除和排序。

帖子详情和列表响应包含兼容字段 `coverImageUrl`，以及按顺序返回的 `media`：

```json
{
  "coverImageUrl": "http://localhost:8080/media/cover.webp",
  "media": [
    { "id": "asset-id", "url": "http://localhost:8080/media/cover.webp", "sortOrder": 0, "isCover": true }
  ]
}
```

当前版本允许 `GUIDE` 和 `GENERAL` 两种类型；标题最多 200 字符，正文最多 50000 字符，最多 10 个标签。帖子编辑接口已随现有发布流程提供；帖子删除、草稿和审核接口留给后续版本。

## 5.1 图片资源

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/files/images` | 登录用户上传 PNG/JPEG/WebP，单张最多 10 MB，返回临时 `assetId` |
| DELETE | `/files/images/{assetId}` | 删除当前用户尚未绑定帖子的临时图片 |

上传资源在发布帖子后变为已绑定状态；未绑定资源不会自动长期保留，生产环境还应增加定时清理任务。

## 6. 评论与互动

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/posts/{id}/comments` | 分页查询评论，支持 `sort=hot/latest` |
| POST | `/posts/{id}/comments` | 创建评论或一级回复 |
| DELETE | `/posts/{id}/comments/{commentId}` | 仅已发布帖子的帖主可删除该帖下的评论，成功返回 `204` 并保留占位 |
| GET | `/posts/{id}/interactions` | 查询当前用户点赞/收藏状态与计数 |
| GET | `/interactions/batch-states?ids=a,b,c` | 批量查询当前用户对多帖的赞/藏状态（H-2：首页 Feed N+1 消除，游客返回全 0） |
| POST/DELETE | `/posts/{id}/interactions/like` | 点赞/取消点赞 |
| POST/DELETE | `/posts/{id}/interactions/favorite` | 收藏/取消收藏 |
| POST | `/interaction-operations` | 提交带操作编号的点赞、取消点赞、收藏或取消收藏 |
| GET | `/interaction-operations/{operationId}` | 查询当前用户的操作结果和数据库中的当前状态 |
| GET/POST/DELETE | `/users/{targetUserId}/follow` | 查询、关注或取消关注作者 |

帖子详情 `commentCount` 统计未删除的顶层评论和一级回复。评论分页的 `meta.totalItems` 包含已删除的占位记录。

提交示例：`POST /api/v1/interaction-operations`，请求体为
`{"operationId":"<UUID>","postId":"<UUID>","type":"LIKE"}`。`type` 也可为
`UNLIKE`、`FAVORITE` 或 `UNFAVORITE`。MQ 模式下确认发送时返回 `202` 和操作编号；明确未受理返回
`INTERACTION_NOT_ACCEPTED`，投递结果未知返回 `INTERACTION_DELIVERY_UNKNOWN`，应使用相同编号查询或重试。
查询返回 `UNKNOWN` 或 `APPLIED`，后者附带直接从数据库读取的当前互动状态和计数；不同用户无法查询该操作。

旧点赞和收藏地址允许在请求头 `Idempotency-Key` 中传入 UUID，行为与新操作接口一致；不携带该头时保留旧的
响应格式，不能在投递结果未知后安全地跨请求重用操作编号。客户端迁移应优先使用新接口或该请求头。
可靠性前提、故障恢复和未满足的保留期验收见 [互动可靠性说明](interaction-reliability.md)。

`app.interaction.window.mode` 的 `window` / `drain` 是服务端投影优化，不改变本节的请求、响应、状态码、`operationId` 语义或 `APPLIED`/`UNKNOWN` 查询契约；窗口提交前的操作仍按原语义查询为 `UNKNOWN`。

## 7. 用户资料

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/users/{userId}` | 公开用户资料 |
| GET | `/users/{userId}/posts` | 公开帖子列表 |
| GET | `/users/me/profile` | 当前用户的帖子、评论、收藏和关注概览 |

## 8. 角色图鉴

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | /characters | 游客分页查询已启用角色；支持 role、attribute、weapon、rarity、keyword、page、pageSize |
| GET | /characters/{slug} | 游客查询单个已启用角色；不存在或下架返回 CHARACTER_NOT_FOUND |

角色响应字段包括 id、slug、name、role、rarity、attribute、weaponType、version、imageUrl 和 description。当前不包含培养材料、技能树或推荐配队。

## 9. 接口演进规则

数据库字段通过 Flyway 迁移演进；不在已发布迁移上直接修改。新增字段优先保持向后兼容，破坏性变化使用新版本路径或明确迁移窗口。前端 API 封装集中放在 `front/src/lib/api.ts`，组件不得自行拼接认证、CSRF 和错误解析逻辑。
