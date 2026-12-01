import type { QueryCacheNotifyEvent, QueryClient } from "@tanstack/react-query";
import { ApiError, type InteractionOperationResult } from "./api";
import {
  beginInteraction,
  calibrateInteraction,
  confirmInteraction,
  interactionBaseKey,
  interactionKey,
  markUnknownInteraction,
  settleInteraction,
  type InteractionKind,
  type InteractionOperation,
  type InteractionValue,
} from "./interaction-state";

/**
 * 通用互动协调器（工单 #212 抽象、#213 三态流转与 APPLIED 直写清理、#214
 * 确认预算与 UNKNOWN 有界保留）。
 *
 * 点赞与收藏复用同一提交 + 操作编号确认的状态机：submit 携带操作编号（后端
 * 返回 202 受理）+ fetchOperation 按操作编号确认，确认走 MySQL 操作记录、
 * 零 Redis。两类互动的缓存 key、操作记录、临时覆盖由 kind 隔离——每个 kind
 * 一份独立 records Map 与 jobs Map，互不污染。
 *
 * 确认到 APPLIED 后走三态生命周期：confirm（落库，临时覆盖保留防闪回）→
 * settle（APPLIED 权威数据直写 post-interactions 基础缓存，移除临时覆盖）。
 * 不触发 refetch、不依赖 staleTime、不增加 Redis 查询。
 *
 * 确认轮询有有限预算（delays，默认 3 轮退避 [500,1500,3000]）：预算内拿到
 * APPLIED 即确认；预算耗尽进入 UNKNOWN 降级，停止轮询、临时覆盖冻结，不再
 * 无限重试。UNKNOWN 有界保留（unknownRetentionMs，独立配置，不绑定
 * staleTime）：窗口内由后续基础查询（post-interactions 缓存更新）校准，一致
 * 进入 settled、不一致以服务端为准清理；超时仍未校准则强制以服务端为准清理，
 * 不判操作失败、不提示用户。UNKNOWN 状态下用户继续操作时，新操作直接以新值、
 * 新 operationId 取代当前覆盖，不阻塞用户操作。
 */
export type Transport = {
  submit: (id: string, postId: string, target: boolean, signal: AbortSignal) => Promise<unknown>;
  query: (id: string, signal: AbortSignal) => Promise<InteractionOperationResult>;
};
type Saved = { postId: string; operation: InteractionOperation; accepted: boolean; ambiguous: boolean; prior?: InteractionOperation };
type StorageLike = Pick<Storage, "getItem" | "setItem">;
/** 处于 UNKNOWN 降级、等待校准或超时清理的记录：操作编号 + 超时定时器。 */
type UnknownRetention = { operationId: string; timer: ReturnType<typeof setTimeout> };

/** UNKNOWN 最大保留时长默认值（毫秒）。独立配置，不绑定 staleTime。 */
export const DEFAULT_UNKNOWN_RETENTION_MS = 60_000;

/** 目标态布尔值与对应计数字段：按 kind 取 operation.value 中属于自己的那部分。 */
function targetOf(kind: InteractionKind, operation: InteractionOperation): boolean {
  return kind === "like" ? operation.value.liked : operation.value.favorited;
}
function countOf(kind: InteractionKind, value: InteractionValue): number {
  return kind === "like" ? value.likeCount : value.favoriteCount;
}

/** 校验 APPLIED 返回的 state 对应本 kind 的目标态与计数为合法数值。 */
function validApplied(kind: InteractionKind, state: InteractionValue): boolean {
  return (
    (kind === "like" ? typeof state.liked === "boolean" : typeof state.favorited === "boolean") &&
    Number.isSafeInteger(countOf(kind, state)) &&
    countOf(kind, state) >= 0
  );
}

/** 基础缓存中的服务端值是否含本 kind 的合法目标态与计数。 */
function validBaseValue(kind: InteractionKind, value: unknown): value is InteractionValue {
  if (!value || typeof value !== "object") return false;
  const v = value as InteractionValue;
  return (kind === "like" ? typeof v.liked === "boolean" : typeof v.favorited === "boolean") && Number.isSafeInteger(countOf(kind, v)) && countOf(kind, v) >= 0;
}

export class InteractionCoordinator {
  private readonly key: string;
  private readonly records = new Map<string, Saved>();
  private readonly jobs = new Map<string, Promise<void>>();
  private readonly abort = new AbortController();
  private readonly retention = new Map<string, UnknownRetention>();
  private readonly unsubscribe: () => void;

  constructor(
    private client: QueryClient,
    private kind: InteractionKind,
    private userId: string,
    private api: Transport,
    private storage: StorageLike,
    private delays = [500, 1500, 3000],
    private onRejected: () => void = () => {},
    private unknownRetentionMs = DEFAULT_UNKNOWN_RETENTION_MS,
  ) {
    this.key = `kuros-interaction-operations-v1:${kind}:${userId}`;
    // 订阅 post-interactions 基础缓存更新：UNKNOWN 窗口内由后续基础查询校准
    // （用户刷新、导航、其他视图触发），不主动轮询、不增加 Redis 查询。
    this.unsubscribe = this.client.getQueryCache().subscribe((event: QueryCacheNotifyEvent) => {
      if (event.type !== "updated") return;
      const query = event.query;
      if (query.queryKey[0] !== "post-interactions") return;
      const postId = query.queryKey[1];
      if (typeof postId !== "string") return;
      if (query.queryKey[2] !== this.userId) return;
      this.onBaseQueryUpdated(postId);
    });
  }

  restore() {
    try {
      const data: unknown = JSON.parse(this.storage.getItem(this.key) ?? "[]");
      if (!Array.isArray(data)) return;
      for (const item of data) {
        if (
          !item ||
          typeof item.postId !== "string" ||
          typeof item.accepted !== "boolean" ||
          typeof item.ambiguous !== "boolean" ||
          !item.operation ||
          typeof item.operation.operationId !== "string" ||
          typeof item.operation.status !== "string" ||
          (item.operation.status !== "pending" &&
            item.operation.status !== "confirmed" &&
            item.operation.status !== "settled" &&
            item.operation.status !== "unknown") ||
          typeof item.operation.value?.liked !== "boolean" ||
          typeof item.operation.value?.favorited !== "boolean" ||
          typeof item.operation.value?.likeCount !== "number" ||
          typeof item.operation.value?.favoriteCount !== "number" ||
          typeof item.operation.previous?.liked !== "boolean" ||
          typeof item.operation.previous?.favorited !== "boolean" ||
          typeof item.operation.previous?.likeCount !== "number" ||
          typeof item.operation.previous?.favoriteCount !== "number"
        )
          continue;
        const saved = item as Saved;
        this.records.set(saved.postId, saved);
        this.client.setQueryData(interactionKey(this.kind, this.userId, saved.postId), saved.operation);
      }
    } catch {
      /* Invalid or unavailable storage cannot restore previous operations. */
    }
    // 恢复时把仍处于 UNKNOWN 的记录重新纳入有界保留（按当前时刻重新计时），
    // 并把其余非终态记录交回 resume 继续确认。
    for (const [postId, record] of this.records) {
      if (record.operation.status === "unknown") this.armRetention(postId);
    }
    this.resume();
  }

  start(postId: string, value: InteractionValue, id = crypto.randomUUID()) {
    if (this.abort.signal.aborted || !beginInteraction(this.client, this.kind, this.userId, postId, value, id)) return false;
    const operation = this.client.getQueryData<InteractionOperation>(interactionKey(this.kind, this.userId, postId))!;
    const previous = this.records.get(postId);
    this.records.set(postId, { postId, operation, accepted: false, ambiguous: false, prior: previous?.accepted ? previous.operation : undefined });
    if (!this.save()) {
      // 保存失败回退：旧 UNKNOWN 记录与其保留定时器原样保留，新操作不生效。
      if (previous) this.records.set(postId, previous);
      else this.records.delete(postId);
      this.client.setQueryData(interactionKey(this.kind, this.userId, postId), previous?.operation ?? null);
      return false;
    }
    // 新操作取代 UNKNOWN：保存成功后清理旧 UNKNOWN 的保留定时器，不再参与。
    const stale = this.retention.get(postId);
    if (stale) {
      clearTimeout(stale.timer);
      this.retention.delete(postId);
    }
    void this.client.cancelQueries({
      predicate: (query) =>
        ["post-interactions", "feed-interaction-states", "community-feed", "community-posts", "search-posts"].includes(String(query.queryKey[0])),
    });
    const previousJob = this.jobs.get(postId);
    if (previousJob) void previousJob.then(() => this.run(postId));
    else this.run(postId);
    return true;
  }

  resume() {
    // UNKNOWN 冻结：停止轮询，交由基础查询校准或超时清理，不重新花预算重试。
    for (const [postId, record] of this.records) if (record.operation.status !== "settled" && record.operation.status !== "unknown") this.run(postId);
  }

  wait(postId: string) {
    return this.jobs.get(postId) ?? Promise.resolve();
  }
  stop() {
    this.abort.abort();
    for (const { timer } of this.retention.values()) clearTimeout(timer);
    this.retention.clear();
    this.unsubscribe();
  }

  private save() {
    try {
      this.storage.setItem(this.key, JSON.stringify([...this.records.values()]));
      return true;
    } catch {
      return false;
    }
  }

  private run(postId: string) {
    if (this.abort.signal.aborted || this.jobs.has(postId)) return;
    const job = this.execute(postId).finally(() => this.jobs.delete(postId));
    this.jobs.set(postId, job);
  }

  private reject(postId: string, saved: Saved) {
    const prior = saved.prior;
    if (
      prior &&
      typeof prior.operationId === "string" &&
      (prior.status === "confirmed" || prior.status === "settled") &&
      typeof prior.value?.liked === "boolean" &&
      typeof prior.value?.favorited === "boolean" &&
      typeof prior.value?.likeCount === "number" &&
      typeof prior.value?.favoriteCount === "number"
    ) {
      this.records.set(postId, { postId, operation: prior, accepted: true, ambiguous: true });
      this.client.setQueryData(interactionKey(this.kind, this.userId, postId), prior);
    } else {
      this.records.delete(postId);
      this.client.setQueryData(interactionKey(this.kind, this.userId, postId), null);
    }
    this.save();
    this.onRejected();
  }

  private async execute(postId: string) {
    const saved = this.records.get(postId);
    if (!saved) return;
    // 已确认（confirmed）的操作：再次确认并完成 settle 直写清理。
    if (saved.operation.status === "confirmed") {
      if (!saved.accepted) return;
      try {
        const id = saved.operation.operationId;
        const result = await this.api.query(id, AbortSignal.any([this.abort.signal, AbortSignal.timeout(8000)]));
        const current = this.client.getQueryData<InteractionOperation | null>(interactionKey(this.kind, this.userId, postId));
        if (
          !this.abort.signal.aborted &&
          current &&
          current.operationId === id &&
          result.status === "APPLIED" &&
          result.state &&
          result.state.postId === postId &&
          validApplied(this.kind, result.state)
        ) {
          // 三态流转补齐：confirm（幂等，状态已是 confirmed 则保持）→ settle
          // （APPLIED 权威数据直写基础缓存，移除临时覆盖）。operationId 守卫
          // 挡住乱序的旧响应覆盖新操作。
          confirmInteraction(this.client, this.kind, this.userId, postId, id, result.state);
          settleInteraction(this.client, this.kind, this.userId, postId, id, result.state);
          this.records.delete(postId);
          this.save();
        }
      } catch {
        /* A later interaction will retry confirmation. */
      }
      return;
    }
    const { operation } = saved;
    const id = operation.operationId;
    const attempts = Math.max(1, this.delays.length);
    for (let attempt = 0; attempt < attempts && !this.abort.signal.aborted; attempt++) {
      if (!saved.accepted) {
        const wasAmbiguous = saved.ambiguous;
        saved.ambiguous = true;
        if (!this.save()) {
          saved.ambiguous = wasAmbiguous;
          return;
        }
        try {
          await this.api.submit(id, postId, targetOf(this.kind, operation), AbortSignal.any([this.abort.signal, AbortSignal.timeout(8000)]));
          if (this.abort.signal.aborted) return;
          saved.accepted = true;
          this.save();
        } catch (error) {
          if (this.abort.signal.aborted) return;
          if (
            !wasAmbiguous &&
            error instanceof ApiError &&
            (error.code === "INTERACTION_NOT_ACCEPTED" || (error.status >= 400 && error.status < 500 && error.status !== 408 && error.status !== 429))
          ) {
            this.reject(postId, saved);
            return;
          }
        }
      }
      try {
        const result = await this.api.query(id, AbortSignal.any([this.abort.signal, AbortSignal.timeout(8000)]));
        if (this.abort.signal.aborted) return;
        if (result.status === "APPLIED" && result.state && result.state.postId === postId && validApplied(this.kind, result.state)) {
          // 三态流转：先 confirm（APPLIED 落库，临时覆盖保留防闪回），再 settle
          // （APPLIED 权威数据直写 post-interactions 基础缓存，移除临时覆盖）。
          // 不触发 refetch、不依赖 staleTime，消除 refetch 读到 Redis 旧数据的窗口。
          confirmInteraction(this.client, this.kind, this.userId, postId, id, result.state);
          settleInteraction(this.client, this.kind, this.userId, postId, id, result.state);
          this.records.delete(postId);
          this.save();
          return;
        }
      } catch {
        if (this.abort.signal.aborted) return;
      }
      if (attempt < attempts - 1)
        await new Promise<void>((resolve) => {
          const timer = setTimeout(resolve, this.delays[attempt]);
          this.abort.signal.addEventListener(
            "abort",
            () => {
              clearTimeout(timer);
              resolve();
            },
            { once: true },
          );
        });
    }
    // 预算耗尽仍未拿到 APPLIED：进入 UNKNOWN 降级，停止轮询、临时覆盖冻结，
    // 交给有界保留（基础查询校准或超时清理）。不判操作失败、不提示用户。
    if (saved.operation.status !== "unknown") {
      markUnknownInteraction(this.client, this.kind, this.userId, postId, id, { unknownAt: Date.now() });
      saved.operation = this.client.getQueryData<InteractionOperation>(interactionKey(this.kind, this.userId, postId))!;
      this.armRetention(postId);
      this.save();
    }
  }

  /** 为处于 UNKNOWN 的记录启动最大保留时长的超时清理定时器。 */
  private armRetention(postId: string) {
    const record = this.records.get(postId);
    if (!record || record.operation.status !== "unknown") return;
    if (this.retention.has(postId)) return;
    const timer = setTimeout(() => {
      this.retention.delete(postId);
      this.expireUnknown(postId);
    }, this.unknownRetentionMs);
    this.retention.set(postId, { operationId: record.operation.operationId, timer });
  }

  /**
   * UNKNOWN 超时：强制以服务端为准清理，不判操作失败、不提示用户。
   *
   * 服务端权威值取自 post-interactions 基础缓存。可读则以该值为准直写并移除
   * 覆盖；不可读（基础缓存缺失）则仅移除覆盖、不写基础缓存——冻结的乐观值不是
   * 权威，写回会污染基础缓存，清理后由后续基础查询自然回填。
   */
  private expireUnknown(postId: string) {
    const record = this.records.get(postId);
    if (!record || record.operation.status !== "unknown") return;
    const serverValue = this.client.getQueryData<InteractionValue | null>(interactionBaseKey(this.userId, postId)) ?? null;
    if (calibrateInteraction(this.client, this.kind, this.userId, postId, record.operation.operationId, serverValue, { expired: true }))
      this.clearRecord(postId);
  }

  /** 基础查询更新触发：若该帖有 UNKNOWN 覆盖，用当前服务端值校准。 */
  private onBaseQueryUpdated(postId: string) {
    const record = this.records.get(postId);
    if (!record || record.operation.status !== "unknown") return;
    const serverValue = this.client.getQueryData<InteractionValue | null>(interactionBaseKey(this.userId, postId));
    if (!serverValue || !validBaseValue(this.kind, serverValue)) return;
    if (calibrateInteraction(this.client, this.kind, this.userId, postId, record.operation.operationId, serverValue)) this.clearRecord(postId);
  }

  /** 记录已从缓存移除时，同步清理内存记录与保留定时器并落盘。 */
  private clearRecord(postId: string) {
    this.records.delete(postId);
    const stale = this.retention.get(postId);
    if (stale) {
      clearTimeout(stale.timer);
      this.retention.delete(postId);
    }
    this.save();
  }
}
