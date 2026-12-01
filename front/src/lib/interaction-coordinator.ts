import type { QueryClient } from "@tanstack/react-query";
import { ApiError, type InteractionOperationResult } from "./api";
import { beginInteraction, confirmInteraction, interactionKey, settleInteraction, type InteractionKind, type InteractionOperation, type InteractionValue } from "./interaction-state";

/**
 * 通用互动协调器（工单 #212 抽象、#213 三态流转与 APPLIED 直写清理）。
 *
 * 点赞与收藏复用同一提交 + 操作编号确认的状态机：submit 携带操作编号（后端
 * 返回 202 受理）+ fetchOperation 按操作编号确认，确认走 MySQL 操作记录、
 * 零 Redis。两类互动的缓存 key、操作记录、临时覆盖由 kind 隔离——每个 kind
 * 一份独立 records Map 与 jobs Map，互不污染。
 *
 * 确认到 APPLIED 后走三态生命周期：confirm（落库，临时覆盖保留防闪回）→
 * settle（APPLIED 权威数据直写 post-interactions 基础缓存，移除临时覆盖）。
 * 不触发 refetch、不依赖 staleTime、不增加 Redis 查询。UNKNOWN 预算、有界
 * 保留、新操作取代是后续工单范围，此处的执行与守卫结构为其预留空间。
 */
export type Transport = {
  submit: (id: string, postId: string, target: boolean, signal: AbortSignal) => Promise<unknown>;
  query: (id: string, signal: AbortSignal) => Promise<InteractionOperationResult>;
};
type Saved = { postId: string; operation: InteractionOperation; accepted: boolean; ambiguous: boolean; prior?: InteractionOperation };
type StorageLike = Pick<Storage, "getItem" | "setItem">;

/** 目标态布尔值与对应计数字段：按 kind 取 operation.value 中属于自己的那部分。 */
function targetOf(kind: InteractionKind, operation: InteractionOperation): boolean {
  return kind === "like" ? operation.value.liked : operation.value.favorited;
}
function countOf(kind: InteractionKind, value: InteractionValue): number {
  return kind === "like" ? value.likeCount : value.favoriteCount;
}

/** 校验 APPLIED 返回的 state 对应本 kind 的目标态与计数为合法数值。 */
function validApplied(kind: InteractionKind, state: InteractionValue): boolean {
  return (kind === "like" ? typeof state.liked === "boolean" : typeof state.favorited === "boolean") &&
    Number.isSafeInteger(countOf(kind, state)) &&
    countOf(kind, state) >= 0;
}

export class InteractionCoordinator {
  private readonly key: string;
  private readonly records = new Map<string, Saved>();
  private readonly jobs = new Map<string, Promise<void>>();
  private readonly abort = new AbortController();

  constructor(
    private client: QueryClient,
    private kind: InteractionKind,
    private userId: string,
    private api: Transport,
    private storage: StorageLike,
    private delays = [500, 1500, 3000],
    private onRejected: () => void = () => {},
  ) {
    this.key = `kuros-interaction-operations-v1:${kind}:${userId}`;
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
          (item.operation.status !== "pending" && item.operation.status !== "confirmed" && item.operation.status !== "settled") ||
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
    this.resume();
  }

  start(postId: string, value: InteractionValue, id = crypto.randomUUID()) {
    if (this.abort.signal.aborted || !beginInteraction(this.client, this.kind, this.userId, postId, value, id)) return false;
    const operation = this.client.getQueryData<InteractionOperation>(interactionKey(this.kind, this.userId, postId))!;
    const previous = this.records.get(postId);
    this.records.set(postId, { postId, operation, accepted: false, ambiguous: false, prior: previous?.accepted ? previous.operation : undefined });
    if (!this.save()) {
      if (previous) this.records.set(postId, previous);
      else this.records.delete(postId);
      this.client.setQueryData(interactionKey(this.kind, this.userId, postId), previous?.operation ?? null);
      return false;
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
    for (const [postId, record] of this.records) if (record.operation.status !== "settled") this.run(postId);
  }

  wait(postId: string) {
    return this.jobs.get(postId) ?? Promise.resolve();
  }
  stop() {
    this.abort.abort();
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
  }
}
