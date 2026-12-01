const API_BASE_URL = (process.env.NEXT_PUBLIC_API_BASE_URL ?? "http://localhost:8080").replace(/\/$/, "");

export type ApiAuthor = { id: string; nickname: string; avatarUrl: string | null; bio: string | null };
export type ApiPostMedia = { id: string; url: string; sortOrder: number; isCover: boolean };

export type ApiPost = {
  id: string;
  type: "GUIDE" | "GENERAL";
  category: string;
  title: string;
  excerpt: string;
  content?: string;
  /** 列表接口可选返回的首图；旧后端未返回时保持无图卡片。 */
  coverImageUrl?: string | null;
  /** 新版接口可选返回的全部配图；未返回时回退到封面或正文图片。 */
  mediaUrls?: string[] | null;
  media?: ApiPostMedia[] | null;
  author: ApiAuthor;
  publishedAt: string;
  viewCount: number;
  likeCount: number;
  favoriteCount: number;
  commentCount: number;
  tags: string[];
};

export type ApiCharacter = {
  id: string;
  slug: string;
  name: string;
  role: string;
  rarity: number;
  attribute: string;
  weaponType: string;
  version: string;
  imageUrl: string;
  description: string;
};

export type ApiPageMeta = { page: number; pageSize: number; totalItems: number; totalPages: number };
type ApiEnvelope<T> = { data: T; meta?: ApiPageMeta };

/**
 * 游标分页结果（切片 #13 / rp-06）。与后端 CursorPageResult 对齐：
 * items 为当页数据，nextCursor 为下一页游标（hasMore=false 时为 null），
 * hasMore 表示是否还有更多——不含 COUNT(*)，深翻页代价恒定。
 */
export type CursorPageResult<T> = { items: T[]; nextCursor: string | null; hasMore: boolean };

/**
 * 全文检索命中条目（切片 #14 se-06）：对接后端 {@code GET /api/v1/search} 的 PostSearchItem。
 *
 * 与 {@link ApiPost} 的差异：搜索是高频读，后端用索引快照「零跨服务往返」组装，故不含
 * {@code author} 对象 / {@code coverImageUrl} / {@code media}（这些都需回 DB/Feign），改带索引冗余的
 * {@code authorId} + {@code authorName} 与 ES 的 {@code highlight} 命中片段。计数/作者名允许秒级滞后
 * （CDC 最终一致），点进详情页时再由 #13 读路径叠加 #11 实时计数。
 */
export type PostSearchItem = {
  id: string;
  type: "GUIDE" | "GENERAL";
  category: string;
  title: string;
  excerpt: string;
  authorId: string;
  authorName: string;
  publishedAt: string;
  viewCount: number;
  likeCount: number;
  favoriteCount: number;
  commentCount: number;
  tags: string[];
  /** key=字段名(title/excerpt/content)，value=<mark> 包裹的命中片段；无命中字段不出现，前端回退原文。 */
  highlight?: Record<string, string[]>;
};

export type AuthUser = { id: string; phone: string; nickname: string; avatarUrl: string | null; bio: string | null; role: "USER" | "ADMIN" };
export type VerificationCode = { expiresIn: number; retryAfter: number; devCode?: string | null };

export type PublicProfile = {
  id: string;
  nickname: string;
  avatarUrl: string | null;
  bio: string | null;
  postCount: number;
  likeCount: number;
};

export type ProfileComment = {
  id: string;
  postId: string;
  postTitle: string;
  parentId: string | null;
  content: string;
  deleted: boolean;
  createdAt: string;
};

export type ProfileOverview = {
  profile: PublicProfile;
  stats: { postCount: number; likeCount: number; commentCount: number };
  posts: { items: ApiPost[]; meta?: ApiPageMeta };
  comments: { items: ProfileComment[]; meta?: ApiPageMeta };
  favorites: { items: ApiPost[]; meta?: ApiPageMeta };
  following: { items: PublicProfile[]; meta?: ApiPageMeta };
  fans: { items: PublicProfile[]; meta?: ApiPageMeta };
};

export class ApiError extends Error {
  constructor(
    public readonly status: number,
    public readonly code?: string,
    message = "API request failed",
  ) {
    super(message);
  }
}

function csrfToken() {
  if (typeof document === "undefined") return undefined;
  return document.cookie
    .split("; ")
    .find((item) => item.startsWith("XSRF-TOKEN="))
    ?.split("=")[1];
}

async function ensureCsrfToken() {
  if (typeof document === "undefined" || csrfToken()) return;
  await requestEnvelope<void>("/api/v1/auth/csrf");
}

async function requestEnvelope<T>(path: string, init: RequestInit = {}): Promise<ApiEnvelope<T> | undefined> {
  const isFormDataBody = typeof FormData !== "undefined" && init.body instanceof FormData;
  const headers = { ...(init.body && !isFormDataBody ? { "Content-Type": "application/json" } : {}), ...init.headers } as Record<string, string>;
  const method = (init.method ?? "GET").toUpperCase();
  const token = csrfToken();
  if (token && !path.startsWith("/api/v1/auth/") && method !== "GET" && method !== "HEAD") headers["X-XSRF-TOKEN"] = decodeURIComponent(token);
  const response = await fetch(API_BASE_URL + path, {
    ...init,
    credentials: "include",
    headers,
  });
  if (!response.ok) {
    let error: { code?: string; message?: string } = {};
    try {
      error = (await response.json()) as { code?: string; message?: string };
    } catch {
      /* Keep the HTTP status. */
    }
    throw new ApiError(response.status, error.code, error.message ?? "API request failed");
  }
  if (response.status === 204) return undefined as unknown as ApiEnvelope<T>;
  return (await response.json()) as ApiEnvelope<T>;
}

async function request<T>(path: string, init: RequestInit = {}): Promise<T> {
  const envelope = await requestEnvelope<T>(path, init);
  return envelope?.data as T;
}

export async function fetchPostPage(
  options: { category?: string; keyword?: string; tag?: string; page?: number; pageSize?: number; sort?: "latest" | "hot" } = {},
) {
  const params = new URLSearchParams();
  params.set("page", String(options.page ?? 1));
  params.set("pageSize", String(options.pageSize ?? 20));
  params.set("sort", options.sort ?? "latest");
  if (options.category && options.category !== "全部") params.set("category", options.category);
  if (options.keyword?.trim()) params.set("keyword", options.keyword.trim());
  if (options.tag?.trim()) params.set("tag", options.tag.trim());
  const envelope = await requestEnvelope<ApiPost[]>("/api/v1/posts?" + params.toString());
  return { items: envelope?.data ?? [], meta: envelope?.meta };
}

export async function fetchPosts(
  options: { category?: string; keyword?: string; tag?: string; page?: number; pageSize?: number; sort?: "latest" | "hot" } = {},
) {
  return (await fetchPostPage(options)).items;
}

/**
 * 关注流（游标分页）：GET /api/v1/feed/following?cursor&limit
 * 后端以是否传 limit 区分游标/offset 模式；cursor 为空表示第一页。
 * 返回 CursorPageResult<ApiPost>：调用方用 nextCursor 透传请求下一页并追加，
 * 不依赖 totalItems，深翻不变慢。未登录时后端返回 401，调用方应引导登录。
 */
export async function fetchFollowingFeedByCursor(options: { cursor?: string | null; limit?: number } = {}): Promise<CursorPageResult<ApiPost>> {
  const params = new URLSearchParams();
  params.set("limit", String(options.limit ?? 20));
  if (options.cursor) params.set("cursor", options.cursor);
  const envelope = await requestEnvelope<CursorPageResult<ApiPost>>("/api/v1/feed/following?" + params.toString());
  const data = envelope?.data;
  return { items: data?.items ?? [], nextCursor: data?.nextCursor ?? null, hasMore: data?.hasMore ?? false };
}

export async function fetchCharacterPage(
  options: { role?: string; attribute?: string; weapon?: string; rarity?: number; keyword?: string; page?: number; pageSize?: number } = {},
) {
  const params = new URLSearchParams({
    page: String(options.page ?? 1),
    pageSize: String(options.pageSize ?? 12),
  });
  // “全部X”哨兵在组件侧归一为 undefined；这里只透传真实筛选值
  if (options.role) params.set("role", options.role);
  if (options.attribute) params.set("attribute", options.attribute);
  if (options.weapon) params.set("weapon", options.weapon);
  if (options.rarity) params.set("rarity", String(options.rarity));
  if (options.keyword?.trim()) params.set("keyword", options.keyword.trim());
  const envelope = await requestEnvelope<ApiCharacter[]>("/api/v1/characters?" + params.toString());
  return { items: envelope?.data ?? [], meta: envelope?.meta };
}

export type ApiNews = {
  id: string;
  slug: string;
  title: string;
  category: string;
  summary: string;
  date: string;
  hot: boolean;
  content: string[];
};

/**
 * 资讯列表（前端审计 H-9）。此前读 mock.ts 的 newsItems 硬编码数组，
 * 改资讯要改前端代码发版；现在由后端维护。
 */
export async function fetchNewsPage(options: { category?: string; page?: number; pageSize?: number } = {}) {
  const params = new URLSearchParams();
  params.set("page", String(options.page ?? 1));
  params.set("pageSize", String(options.pageSize ?? 20));
  if (options.category && options.category !== "全部") params.set("category", options.category);
  const envelope = await requestEnvelope<ApiNews[]>("/api/v1/news?" + params.toString());
  return { items: envelope?.data ?? [], meta: envelope?.meta };
}

export async function fetchNews(slug: string) {
  const envelope = await requestEnvelope<ApiNews>("/api/v1/news/" + encodeURIComponent(slug));
  return envelope?.data;
}

export type ApiEchoSet = {
  id: string;
  slug: string;
  name: string;
  effect: string;
  location: string;
  role: string;
  description: string;
  /** 关联攻略 slug；未关联时为 null——前端据此决定是否渲染攻略按钮 */
  guideSlug: string | null;
};

/**
 * 声骸列表（前端审计 H-9）。此前读 mock.ts 的 echoSets 硬编码数组，
 * 改声骸数据要改前端代码发版；现在由后端维护。
 */
export async function fetchEchoPage(options: { role?: string; page?: number; pageSize?: number } = {}) {
  const params = new URLSearchParams();
  params.set("page", String(options.page ?? 1));
  params.set("pageSize", String(options.pageSize ?? 20));
  if (options.role) params.set("role", options.role);
  const envelope = await requestEnvelope<ApiEchoSet[]>("/api/v1/echoes?" + params.toString());
  return { items: envelope?.data ?? [], meta: envelope?.meta };
}

export async function fetchEchoSet(slug: string) {
  const envelope = await requestEnvelope<ApiEchoSet>("/api/v1/echoes/" + encodeURIComponent(slug));
  return envelope?.data;
}

export function fetchCharacter(slug: string) {
  return request<ApiCharacter>("/api/v1/characters/" + encodeURIComponent(slug));
}

export function fetchPost(id: string) {
  return request<ApiPost>("/api/v1/posts/" + encodeURIComponent(id));
}

/**
 * 全文检索（切片 #14 se-06）：{@code GET /api/v1/search}，走 ES（ik 分词 + search_after 深翻）。
 *
 * 复用 #13 游标契约 {@link CursorPageResult}：{@code nextCursor} 透传下一页、{@code hasMore} 控「加载更多」，
 * 不含 COUNT(*)，深翻代价恒定（对齐后端 SearchController）。sort 默认 relevance（相关度），可选 latest/hot。
 *
 * 与 {@link fetchPostPage}（{@code /api/v1/posts?keyword=} 的 MySQL LIKE 轻量筛选）并存、互不影响：
 * 社区约定「keyword 为空走 /api/v1/posts 浏览、非空走本函数走 ES」，故调用方仅在有关键词时用本函数。
 *
 * ES 软依赖降级：后端不可用时返回 503(code=SERVICE_UNAVAILABLE)，此处抛 {@link ApiError} 交调用方区分
 * 「搜索暂不可用」(503) 与「后端整体不可用→本地 Demo 回退」(其他错误)。
 */
export async function searchPosts(
  options: {
    keyword?: string;
    category?: string;
    tag?: string;
    type?: "GUIDE" | "GENERAL";
    sort?: "relevance" | "latest" | "hot";
    cursor?: string | null;
    limit?: number;
  } = {},
): Promise<CursorPageResult<PostSearchItem>> {
  const params = new URLSearchParams();
  params.set("limit", String(options.limit ?? 10));
  params.set("sort", options.sort ?? "relevance");
  if (options.keyword?.trim()) params.set("keyword", options.keyword.trim());
  if (options.category && options.category !== "全部") params.set("category", options.category);
  if (options.tag?.trim()) params.set("tag", options.tag.trim());
  if (options.type) params.set("type", options.type);
  if (options.cursor) params.set("cursor", options.cursor);
  const envelope = await requestEnvelope<CursorPageResult<PostSearchItem>>("/api/v1/search?" + params.toString());
  const data = envelope?.data;
  return { items: data?.items ?? [], nextCursor: data?.nextCursor ?? null, hasMore: data?.hasMore ?? false };
}

export type CreatePostInput = {
  type: "GUIDE" | "GENERAL";
  category: string;
  title: string;
  excerpt?: string;
  content: string;
  tags: string[];
  mediaAssetIds?: string[];
};

export function createPost(input: CreatePostInput) {
  return ensureCsrfToken().then(() => request<ApiPost>("/api/v1/posts", { method: "POST", body: JSON.stringify(input) }));
}

export function updatePost(postId: string, input: CreatePostInput) {
  return ensureCsrfToken().then(() => request<ApiPost>(`/api/v1/posts/${encodeURIComponent(postId)}`, { method: "PUT", body: JSON.stringify(input) }));
}

export function deletePost(postId: string) {
  return ensureCsrfToken().then(() => request<void>(`/api/v1/posts/${encodeURIComponent(postId)}`, { method: "DELETE" }));
}

export type ReportTargetType = "POST" | "COMMENT";
export type ReportReason = "SPAM" | "ABUSE" | "MISINFORMATION" | "OTHER";
export type ReportStatus = "PENDING" | "CONFIRMED" | "REJECTED";
export type ApiReport = {
  id: string;
  reporterId: string;
  targetType: ReportTargetType;
  targetId: string;
  targetTitle: string | null;
  targetExcerpt: string | null;
  targetPostId: string | null;
  reason: ReportReason;
  status: ReportStatus;
  handledBy: string | null;
  handledAt: string | null;
  handlingNote: string | null;
  createdAt: string;
};

export function createReport(targetType: ReportTargetType, targetId: string, reason: ReportReason) {
  return ensureCsrfToken().then(() =>
    request<ApiReport>(`/api/v1/reports/${targetType}/${encodeURIComponent(targetId)}`, {
      method: "POST",
      body: JSON.stringify({ reason }),
    }),
  );
}

export async function fetchAdminReports(status?: ReportStatus, page = 1, pageSize = 20) {
  const params = new URLSearchParams({ page: String(page), pageSize: String(pageSize) });
  if (status) params.set("status", status);
  const envelope = await requestEnvelope<ApiReport[]>(`/api/v1/admin/reports?${params.toString()}`);
  return { items: envelope?.data ?? [], meta: envelope?.meta };
}

export function handleReport(reportId: string, action: "CONFIRM" | "REJECT", note?: string) {
  return ensureCsrfToken().then(() =>
    request<ApiReport>(`/api/v1/admin/reports/${encodeURIComponent(reportId)}/handle`, {
      method: "POST",
      body: JSON.stringify({ action, note: note?.trim() || null }),
    }),
  );
}

export type UploadedImage = { assetId: string; url: string; originalName: string | null; contentType: string; size: number };

export function uploadImage(file: File) {
  const formData = new FormData();
  formData.append("file", file);
  return ensureCsrfToken().then(() => request<UploadedImage>("/api/v1/files/images", { method: "POST", body: formData }));
}

export function deleteImage(assetId: string) {
  return ensureCsrfToken().then(() => request<void>(`/api/v1/files/images/${encodeURIComponent(assetId)}`, { method: "DELETE" }));
}

export type PostInteraction = {
  postId: string;
  likeCount: number;
  favoriteCount: number;
  liked: boolean;
  favorited: boolean;
};

export function fetchPostInteractions(postId: string) {
  return request<PostInteraction>(`/api/v1/posts/${encodeURIComponent(postId)}/interactions`);
}

/**
 * 批量读「当前用户对一批帖子的赞/藏状态」（H-2：首页 Feed N+1 消除）。
 *
 * 为什么不用 N 次 fetchPostInteractions：一屏 20 帖 = 21 个请求，浏览器
 * HTTP/1.1 只有 6 条并发，实际分 4 批才完成，首屏被拖慢。而列表接口早已
 * 返回 likeCount/favoriteCount，卡片计数不需要额外请求——N+1 只发生在
 * "当前用户是否已赞/已藏"这个 per-user 状态上，一次批量查询即可覆盖。
 *
 * 返回 Map 而非数组：调用方按 postId 查自己的状态，O(1)，不必先建索引。
 * 未登录时后端返回全 0（游客没有关系状态），此处照样返回全 false——
 * 与 fetchPostInteractions 的未登录语义保持一致。
 */
export async function fetchPostInteractionsBatch(postIds: string[]): Promise<Map<string, { liked: boolean; favorited: boolean }>> {
  if (postIds.length === 0) return new Map();
  const envelope = await requestEnvelope<Record<string, [number, number]>>(`/api/v1/interactions/batch-states?ids=${encodeURIComponent(postIds.join(","))}`);
  const result = new Map<string, { liked: boolean; favorited: boolean }>();
  for (const [postId, state] of Object.entries(envelope?.data ?? {})) {
    result.set(postId, { liked: state[0] === 1, favorited: state[1] === 1 });
  }
  return result;
}

export type ApiComment = {
  id: string;
  parentId: string | null;
  author: ApiAuthor;
  content: string;
  deleted: boolean;
  likeCount: number;
  createdAt: string;
};

export async function fetchComments(postId: string, options: { page?: number; pageSize?: number; sort?: "latest" | "hot" } = {}) {
  const params = new URLSearchParams({
    page: String(options.page ?? 1),
    pageSize: String(options.pageSize ?? 20),
    sort: options.sort ?? "hot",
  });
  const envelope = await requestEnvelope<ApiComment[]>(`/api/v1/posts/${encodeURIComponent(postId)}/comments?${params.toString()}`);
  return { items: envelope?.data ?? [], meta: envelope?.meta };
}

export function createComment(postId: string, content: string, parentId?: string | null) {
  return ensureCsrfToken().then(() =>
    request<ApiComment>(`/api/v1/posts/${encodeURIComponent(postId)}/comments`, {
      method: "POST",
      body: JSON.stringify({ content, parentId: parentId ?? null }),
    }),
  );
}

export function deleteComment(postId: string, commentId: string) {
  return ensureCsrfToken().then(() =>
    request<void>(`/api/v1/posts/${encodeURIComponent(postId)}/comments/${encodeURIComponent(commentId)}`, { method: "DELETE" }),
  );
}

export function requestVerificationCode(phone: string) {
  return request<VerificationCode>("/api/v1/auth/code", { method: "POST", body: JSON.stringify({ phone }) });
}

export function loginWithPhone(phone: string, code: string) {
  return request<AuthUser>("/api/v1/auth/login", { method: "POST", body: JSON.stringify({ phone, code }) });
}

export async function fetchCurrentUser() {
  try {
    return await request<AuthUser>("/api/v1/auth/me");
  } catch (error) {
    if (error instanceof ApiError && error.status === 401) return null;
    throw error;
  }
}

export function fetchPublicProfile(userId: string) {
  return request<PublicProfile>(`/api/v1/users/${encodeURIComponent(userId)}`);
}

export type UserFollow = { targetUserId: string; followerCount: number; followed: boolean };

export function fetchUserFollow(userId: string) {
  return request<UserFollow>(`/api/v1/users/${encodeURIComponent(userId)}/follow`);
}

export function followUser(userId: string) {
  return ensureCsrfToken().then(() => request<UserFollow>(`/api/v1/users/${encodeURIComponent(userId)}/follow`, { method: "POST" }));
}

export function unfollowUser(userId: string) {
  return ensureCsrfToken().then(() => request<UserFollow>(`/api/v1/users/${encodeURIComponent(userId)}/follow`, { method: "DELETE" }));
}

export async function fetchPublicProfilePosts(userId: string, options: { page?: number; pageSize?: number } = {}) {
  const params = new URLSearchParams({
    page: String(options.page ?? 1),
    pageSize: String(options.pageSize ?? 20),
  });
  const envelope = await requestEnvelope<ApiPost[]>(`/api/v1/users/${encodeURIComponent(userId)}/posts?${params.toString()}`);
  return { items: envelope?.data ?? [], meta: envelope?.meta };
}

export async function fetchMyProfile(options: { page?: number; pageSize?: number } = {}) {
  const params = new URLSearchParams({
    page: String(options.page ?? 1),
    pageSize: String(options.pageSize ?? 20),
  });
  return request<ProfileOverview>(`/api/v1/users/me/profile?${params.toString()}`);
}

export function logoutFromApi() {
  return request<void>("/api/v1/auth/logout", { method: "POST" });
}

/**
 * 互动操作确认结果（工单 #212）：点赞与收藏共用同一确认接口。
 *
 * APPLIED 的 state 直接来自后端 findOperation——查询 posts、post_likes、
 * post_favorites 表落库完成态，不经 Redis，是权威快照。state 含点赞与收藏
 * 的全部字段，但每个 kind 只读写自己那部分，互不污染。
 */
export type InteractionOperationResult =
  | { status: "UNKNOWN" }
  | {
      status: "APPLIED";
      state: { postId: string; liked: boolean; favorited: boolean; likeCount: number; favoriteCount: number };
    };

/** 复用同一交互操作接口提交互动操作，按目标态区分 LIKE/UNLIKE 或 FAVORITE/UNFAVORITE。 */
async function submitInteractionOperation(operationId: string, postId: string, type: "LIKE" | "UNLIKE" | "FAVORITE" | "UNFAVORITE", signal?: AbortSignal) {
  await ensureCsrfToken();
  return request<unknown>("/api/v1/interaction-operations", {
    method: "POST",
    body: JSON.stringify({ operationId, postId, type }),
    signal,
  });
}

/** 提交点赞操作：目标态为「已赞」。 */
export function submitLikeOperation(operationId: string, postId: string, liked: boolean, signal?: AbortSignal) {
  return submitInteractionOperation(operationId, postId, liked ? "LIKE" : "UNLIKE", signal);
}

/** 提交收藏操作：目标态为「已藏」（工单 #212：收藏改为操作编号确认，零 Redis）。 */
export function submitFavoriteOperation(operationId: string, postId: string, favorited: boolean, signal?: AbortSignal) {
  return submitInteractionOperation(operationId, postId, favorited ? "FAVORITE" : "UNFAVORITE", signal);
}

/**
 * 按操作编号确认互动操作，返回 APPLIED 权威数据或 UNKNOWN。
 *
 * 点赞与收藏复用同一确认接口：确认路径只查 MySQL 操作记录，零 Redis 访问。
 * state 校验包含点赞与收藏的计数字段，缺一不可——任何缺失都视为非法响应。
 */
export async function fetchInteractionOperation(operationId: string, signal?: AbortSignal): Promise<InteractionOperationResult> {
  const result = await request<unknown>(`/api/v1/interaction-operations/${encodeURIComponent(operationId)}`, { signal });
  if (!result || typeof result !== "object" || !("status" in result)) throw new Error("Invalid operation response");
  if (result.status === "UNKNOWN") return { status: "UNKNOWN" };
  if (
    result.status === "APPLIED" &&
    "state" in result &&
    result.state &&
    typeof result.state === "object" &&
    "postId" in result.state &&
    typeof result.state.postId === "string" &&
    "liked" in result.state &&
    typeof result.state.liked === "boolean" &&
    "favorited" in result.state &&
    typeof result.state.favorited === "boolean" &&
    "likeCount" in result.state &&
    typeof result.state.likeCount === "number" &&
    Number.isSafeInteger(result.state.likeCount) &&
    result.state.likeCount >= 0 &&
    "favoriteCount" in result.state &&
    typeof result.state.favoriteCount === "number" &&
    Number.isSafeInteger(result.state.favoriteCount) &&
    result.state.favoriteCount >= 0
  ) {
    return {
      status: "APPLIED",
      state: {
        postId: result.state.postId,
        liked: result.state.liked,
        favorited: result.state.favorited,
        likeCount: result.state.likeCount,
        favoriteCount: result.state.favoriteCount,
      },
    };
  }
  throw new Error("Invalid operation response");
}

/** 点赞确认（保留导出名，复用通用确认接口）。 */
export const fetchLikeOperation = fetchInteractionOperation;

/** 收藏确认（工单 #212：与点赞同构，复用通用确认接口）。 */
export const fetchFavoriteOperation = fetchInteractionOperation;
