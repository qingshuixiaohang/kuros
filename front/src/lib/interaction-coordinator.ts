import type { QueryClient } from "@tanstack/react-query";
import { ApiError, type InteractionOperationResult } from "./api";
import { beginInteraction, confirmInteraction, interactionKey, type InteractionKind, type InteractionOperation, type InteractionValue } from "./interaction-state";

/**
 * 通用互动协调器（工单 #212：抽象 LikeCoordinator/LikeState 为通用框架）。
 *
 * 点赞与收藏复用同一提交 + 操作编号确认的状态机：submit 携带操作编号（后端
 * 返回 202 受理）+ fetchOperation 按操作编号确认，确认走 MySQL 操作记录、
 * 零 Redis。两类互动的缓存 key、操作记录、临时覆盖由 kind 隔离——每个 kind
 * 一份独立 records Map 与 jobs Map，互不污染。
 *
 * 本工单保持现状的 pending 布尔两态；三态流转（pending→confirmed→settled）、
 * APPLIED 直写清理、UNKNOWN 预算是后续工单范围，此处的执行与守卫结构为扩展
 * 预留空间。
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
          typeof item.operation.pending !== "boolean" ||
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
    for (const [postId, record] of this.records) if (record.operation.pending || record.accepted) this.run(postId);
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
      prior.pending === false &&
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
    if (!saved.operation.pending) {
      if (!saved.accepted) return;
      try {
        const id = saved.operation.operationId;
        const result = await this.api.query(id, AbortSignal.any([this.abort.signal, AbortSignal.timeout(8000)]));
        const current = this.client.getQueryData<InteractionOperation>(interactionKey(this.kind, this.userId, postId));
        if (
          !this.abort.signal.aborted &&
          current &&
          !current.pending &&
          current.operationId === id &&
          result.status === "APPLIED" &&
          result.state &&
          result.state.postId === postId &&
          validApplied(this.kind, result.state)
        ) {
          // 按 kind 合并 APPLIED 权威数据，保留其他互动字段，避免跨类污染
          const merged: InteractionValue =
            this.kind === "like"
              ? { liked: result.state.liked, favorited: current.value.favorited, likeCount: result.state.likeCount, favoriteCount: current.value.favoriteCount }
              : { liked: current.value.liked, favorited: result.state.favorited, likeCount: current.value.likeCount, favoriteCount: result.state.favoriteCount };
          saved.operation = { ...current, value: merged };
          this.client.setQueryData(interactionKey(this.kind, this.userId, postId), saved.operation);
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
          confirmInteraction(this.client, this.kind, this.userId, postId, id, result.state);
          saved.operation = this.client.getQueryData<InteractionOperation>(interactionKey(this.kind, this.userId, postId))!;
          this.save();
          void this.client.invalidateQueries({ queryKey: ["post-interactions", postId] });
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
