import { describe, expect, it } from "vitest";
import { QueryClient } from "@tanstack/react-query";
import {
  beginInteraction,
  calibrateInteraction,
  confirmInteraction,
  interactionBaseKey,
  interactionKey,
  markUnknownInteraction,
  readInteraction,
  settleInteraction,
} from "../interaction-state";
import type { InteractionValue } from "../interaction-state";

const LIKE_BASE: InteractionValue = { liked: false, favorited: false, likeCount: 5, favoriteCount: 0 };
const FAVORITE_BASE: InteractionValue = { liked: false, favorited: false, likeCount: 5, favoriteCount: 3 };

describe("shared interaction state", () => {
  it("overlays the selected state immediately for like", () => {
    const client = new QueryClient();
    beginInteraction(client, "like", "user-a", "post-a", LIKE_BASE, "op-1");
    expect(readInteraction(client, "like", "user-a", "post-a", LIKE_BASE)).toEqual({
      liked: true,
      favorited: false,
      likeCount: 6,
      favoriteCount: 0,
      pending: true,
      status: "pending",
    });
  });

  it("overlays the selected state immediately for favorite", () => {
    const client = new QueryClient();
    beginInteraction(client, "favorite", "user-a", "post-a", FAVORITE_BASE, "op-1");
    expect(readInteraction(client, "favorite", "user-a", "post-a", FAVORITE_BASE)).toEqual({
      liked: false,
      favorited: true,
      likeCount: 5,
      favoriteCount: 4,
      pending: true,
      status: "pending",
    });
  });

  it("keeps like and favorite records isolated by cache key", () => {
    const client = new QueryClient();
    beginInteraction(client, "like", "user-a", "post-a", LIKE_BASE, "op-like");
    // 收藏覆盖写入不影响点赞记录，点赞读取仍看到自己的乐观值
    expect(readInteraction(client, "like", "user-a", "post-a", LIKE_BASE)).toEqual({
      liked: true,
      favorited: false,
      likeCount: 6,
      favoriteCount: 0,
      pending: true,
      status: "pending",
    });
    // 收藏尚未开始，读取回退到 base
    expect(readInteraction(client, "favorite", "user-a", "post-a", FAVORITE_BASE)).toEqual({
      liked: false,
      favorited: false,
      likeCount: 5,
      favoriteCount: 3,
      pending: false,
      status: "settled",
    });
    expect(interactionKey("like", "user-a", "post-a")).not.toEqual(interactionKey("favorite", "user-a", "post-a"));
  });

  it("blocks a second operation on the same kind until a terminal result", () => {
    const client = new QueryClient();
    expect(beginInteraction(client, "favorite", "a", "p", FAVORITE_BASE, "one")).toBe(true);
    expect(beginInteraction(client, "favorite", "a", "p", { ...FAVORITE_BASE, favorited: true, favoriteCount: 4 }, "two")).toBe(false);
  });

  it("lets a different kind operate concurrently on the same post", () => {
    const client = new QueryClient();
    expect(beginInteraction(client, "like", "a", "p", LIKE_BASE, "like-op")).toBe(true);
    expect(beginInteraction(client, "favorite", "a", "p", FAVORITE_BASE, "fav-op")).toBe(true);
  });

  it("keeps the authoritative result over stale ordinary reads", () => {
    const client = new QueryClient();
    beginInteraction(client, "favorite", "a", "p", FAVORITE_BASE, "one");
    confirmInteraction(client, "favorite", "a", "p", "one", {
      liked: false,
      favorited: true,
      likeCount: 5,
      favoriteCount: 9,
    });
    // confirmed：APPLIED 权威值覆盖临时值，但临时覆盖仍保留防闪回，pending 仍为 true
    expect(readInteraction(client, "favorite", "a", "p", FAVORITE_BASE)).toEqual({
      liked: false,
      favorited: true,
      likeCount: 5,
      favoriteCount: 9,
      pending: true,
      status: "confirmed",
    });
  });

  it("ignores a confirm whose operation id no longer matches", () => {
    const client = new QueryClient();
    beginInteraction(client, "like", "a", "p", LIKE_BASE, "one");
    // 模拟新操作已开始（新 operationId 取代旧记录），旧编号的确认不应覆盖新操作
    // 直接写入一条新操作，使当前覆盖的 operationId 变为 "two"
    client.setQueryData(interactionKey("like", "a", "p"), {
      operationId: "two",
      value: { liked: true, favorited: false, likeCount: 6, favoriteCount: 0 },
      previous: LIKE_BASE,
      status: "pending",
    });
    confirmInteraction(client, "like", "a", "p", "one", {
      liked: false,
      favorited: false,
      likeCount: 5,
      favoriteCount: 0,
    });
    expect(readInteraction(client, "like", "a", "p", LIKE_BASE)).toEqual({
      liked: true,
      favorited: false,
      likeCount: 6,
      favoriteCount: 0,
      pending: true,
      status: "pending",
    });
  });

  describe("three-state lifecycle", () => {
    it("flows pending -> confirmed -> settled across confirm then settle", () => {
      const client = new QueryClient();
      const applied = { liked: true, favorited: false, likeCount: 7, favoriteCount: 0 };
      beginInteraction(client, "like", "a", "p", LIKE_BASE, "op");
      // pending：确认中，临时覆盖生效，pending=true
      expect(readInteraction(client, "like", "a", "p", LIKE_BASE)).toEqual({
        liked: true,
        favorited: false,
        likeCount: 6,
        favoriteCount: 0,
        pending: true,
        status: "pending",
      });
      // confirmed：APPLIED 落库，临时覆盖仍保留防闪回，pending 仍为 true
      confirmInteraction(client, "like", "a", "p", "op", applied);
      expect(readInteraction(client, "like", "a", "p", LIKE_BASE)).toEqual({ ...applied, pending: true, status: "confirmed" });
      // settled：权威数据已直写基础缓存，临时覆盖移除，以服务端数据为准，pending=false
      settleInteraction(client, "like", "a", "p", "op", applied);
      // 覆盖移除后读取回退到 fallback；真实组件传入的是已直写的基础缓存（含 APPLIED 值）
      expect(readInteraction(client, "like", "a", "p", applied)).toEqual({ ...applied, pending: false, status: "settled" });
    });

    it("writes APPLIED authoritative data to the base cache on settle", () => {
      const client = new QueryClient();
      beginInteraction(client, "like", "a", "p", LIKE_BASE, "op");
      confirmInteraction(client, "like", "a", "p", "op", { liked: true, favorited: false, likeCount: 7, favoriteCount: 0 });
      // 直写前基础缓存为空，直写后含 APPLIED 权威数据
      expect(client.getQueryData(["post-interactions", "p", "a"])).toBeUndefined();
      settleInteraction(client, "like", "a", "p", "op", { liked: true, favorited: false, likeCount: 7, favoriteCount: 0 });
      expect(client.getQueryData<InteractionValue>(["post-interactions", "p", "a"])).toEqual({ liked: true, favorited: false, likeCount: 7, favoriteCount: 0 });
    });

    it("merges the APPLIED data into the base cache without clobbering the other interaction kind", () => {
      const client = new QueryClient();
      // 基础缓存已有收藏权威值，点赞确认后只应更新点赞字段
      client.setQueryData<InteractionValue>(["post-interactions", "p", "a"], { liked: false, favorited: true, likeCount: 5, favoriteCount: 9 });
      beginInteraction(client, "like", "a", "p", { liked: false, favorited: true, likeCount: 5, favoriteCount: 9 }, "op");
      confirmInteraction(client, "like", "a", "p", "op", { liked: true, favorited: true, likeCount: 7, favoriteCount: 9 });
      settleInteraction(client, "like", "a", "p", "op", { liked: true, favorited: true, likeCount: 7, favoriteCount: 9 });
      // 收藏字段保持基础缓存原值，点赞字段写入 APPLIED 权威值
      expect(client.getQueryData<InteractionValue>(["post-interactions", "p", "a"])).toEqual({ liked: true, favorited: true, likeCount: 7, favoriteCount: 9 });
    });

    it("removes the temporary overlay on settle", () => {
      const client = new QueryClient();
      beginInteraction(client, "like", "a", "p", LIKE_BASE, "op");
      confirmInteraction(client, "like", "a", "p", "op", { liked: true, favorited: false, likeCount: 7, favoriteCount: 0 });
      settleInteraction(client, "like", "a", "p", "op", { liked: true, favorited: false, likeCount: 7, favoriteCount: 0 });
      // 临时覆盖移除：互动操作缓存置空（null，与拒绝回退路径一致）
      expect(client.getQueryData(interactionKey("like", "a", "p"))).toBeNull();
    });

    it("guards the base-cache write with the operation id (stale APPLIED cannot settle)", () => {
      const client = new QueryClient();
      beginInteraction(client, "like", "a", "p", LIKE_BASE, "one");
      // 新操作已取代旧覆盖，当前 operationId 为 "two"
      client.setQueryData(interactionKey("like", "a", "p"), {
        operationId: "two",
        value: { liked: true, favorited: false, likeCount: 6, favoriteCount: 0 },
        previous: LIKE_BASE,
        status: "pending",
      });
      // 旧操作 "one" 的 APPLIED 直写被 operationId 守卫拒绝：不写基础缓存、不移除覆盖
      settleInteraction(client, "like", "a", "p", "one", { liked: false, favorited: false, likeCount: 5, favoriteCount: 0 });
      expect(client.getQueryData(["post-interactions", "p", "a"])).toBeUndefined();
      expect(client.getQueryData(interactionKey("like", "a", "p"))).not.toBeUndefined();
    });

    it("does not settle a terminal operation whose id no longer matches", () => {
      const client = new QueryClient();
      beginInteraction(client, "like", "a", "p", LIKE_BASE, "one");
      confirmInteraction(client, "like", "a", "p", "one", { liked: true, favorited: false, likeCount: 7, favoriteCount: 0 });
      // 乱序：新操作已开始，旧编号的 settled 不应落库
      client.setQueryData(interactionKey("like", "a", "p"), {
        operationId: "two",
        value: { liked: false, favorited: false, likeCount: 5, favoriteCount: 0 },
        previous: LIKE_BASE,
        status: "pending",
      });
      settleInteraction(client, "like", "a", "p", "one", { liked: true, favorited: false, likeCount: 7, favoriteCount: 0 });
      expect(client.getQueryData(["post-interactions", "p", "a"])).toBeUndefined();
      // 新操作的覆盖仍在
      expect(readInteraction(client, "like", "a", "p", LIKE_BASE)).toEqual({
        liked: false,
        favorited: false,
        likeCount: 5,
        favoriteCount: 0,
        pending: true,
        status: "pending",
      });
    });

    it("lets a new operation start after a settled operation (terminal)", () => {
      const client = new QueryClient();
      beginInteraction(client, "like", "a", "p", LIKE_BASE, "one");
      confirmInteraction(client, "like", "a", "p", "one", { liked: true, favorited: false, likeCount: 7, favoriteCount: 0 });
      settleInteraction(client, "like", "a", "p", "one", { liked: true, favorited: false, likeCount: 7, favoriteCount: 0 });
      // settled 是终态，新操作不再被同 kind 阻塞
      expect(beginInteraction(client, "like", "a", "p", { liked: true, favorited: false, likeCount: 7, favoriteCount: 0 }, "two")).toBe(true);
    });
  });

  describe("UNKNOWN degraded state (ticket #214)", () => {
    it("keeps the frozen overlay when the confirmation budget is exhausted", () => {
      const client = new QueryClient();
      beginInteraction(client, "like", "a", "p", LIKE_BASE, "op");
      markUnknownInteraction(client, "like", "a", "p", "op", { unknownAt: 1000 });
      // UNKNOWN：临时覆盖冻结，仍暴露用户刚才点击的值，pending 仍为 true（确认中语义）
      expect(readInteraction(client, "like", "a", "p", LIKE_BASE)).toEqual({
        liked: true,
        favorited: false,
        likeCount: 6,
        favoriteCount: 0,
        pending: true,
        status: "unknown",
      });
      const saved = client.getQueryData<{ status: string; unknownAt?: number }>(interactionKey("like", "a", "p"));
      expect(saved?.status).toBe("unknown");
      expect(saved?.unknownAt).toBe(1000);
    });

    it("exposes unknown as a distinct status so components can distinguish the degraded state", () => {
      const client = new QueryClient();
      beginInteraction(client, "like", "a", "p", LIKE_BASE, "op");
      markUnknownInteraction(client, "like", "a", "p", "op", { unknownAt: 1000 });
      const read = readInteraction(client, "like", "a", "p", LIKE_BASE);
      // 组件层能识别降级态：status 明确为 unknown，而非被折叠进 pending 布尔
      expect(read.status).toBe("unknown");
      // pending 仍为 true，保留 UI「确认中」的加载语义，不被破坏
      expect(read.pending).toBe(true);
    });

    it("reports status settled when no overlay is present", () => {
      const client = new QueryClient();
      // 无临时覆盖：以基础值为准，状态为 settled，pending=false
      expect(readInteraction(client, "like", "a", "p", LIKE_BASE)).toEqual({ ...LIKE_BASE, pending: false, status: "settled" });
    });

    it("lets a new operation take over the UNKNOWN state with a fresh operation id", () => {
      const client = new QueryClient();
      beginInteraction(client, "like", "a", "p", LIKE_BASE, "one");
      markUnknownInteraction(client, "like", "a", "p", "one", { unknownAt: 1000 });
      // UNKNOWN 非终态但允许新操作取代：新值、新 operationId
      expect(beginInteraction(client, "like", "a", "p", LIKE_BASE, "two")).toBe(true);
      const operation = client.getQueryData<{ operationId: string; status: string; unknownAt?: number }>(interactionKey("like", "a", "p"));
      expect(operation?.operationId).toBe("two");
      expect(operation?.status).toBe("pending");
      expect(operation?.unknownAt).toBeUndefined();
    });

    it("settles the overlay when a base read calibrates to the same value", () => {
      const client = new QueryClient();
      const applied = { liked: true, favorited: false, likeCount: 6, favoriteCount: 0 };
      beginInteraction(client, "like", "a", "p", LIKE_BASE, "op");
      markUnknownInteraction(client, "like", "a", "p", "op", { unknownAt: 1000 });
      // 基础查询值与临时状态一致：APPLIED 权威数据直写基础缓存，移除临时覆盖
      calibrateInteraction(client, "like", "a", "p", "op", applied);
      expect(client.getQueryData<InteractionValue>(interactionBaseKey("a", "p"))).toEqual(applied);
      expect(client.getQueryData(interactionKey("like", "a", "p"))).toBeNull();
    });

    it("cleans up with the server value when a base read calibrates to a different value", () => {
      const client = new QueryClient();
      // 服务端权威值与本地临时值不一致：以服务端为准清理，不写入本 kind 的乐观值
      client.setQueryData<InteractionValue>(interactionBaseKey("a", "p"), { liked: false, favorited: false, likeCount: 5, favoriteCount: 0 });
      beginInteraction(client, "like", "a", "p", LIKE_BASE, "op");
      markUnknownInteraction(client, "like", "a", "p", "op", { unknownAt: 1000 });
      calibrateInteraction(client, "like", "a", "p", "op", { liked: false, favorited: false, likeCount: 5, favoriteCount: 0 });
      expect(client.getQueryData(interactionKey("like", "a", "p"))).toBeNull();
      expect(client.getQueryData<InteractionValue>(interactionBaseKey("a", "p"))).toEqual({ liked: false, favorited: false, likeCount: 5, favoriteCount: 0 });
    });

    it("ignores a stale calibration whose operation id no longer matches", () => {
      const client = new QueryClient();
      beginInteraction(client, "like", "a", "p", LIKE_BASE, "one");
      markUnknownInteraction(client, "like", "a", "p", "one", { unknownAt: 1000 });
      // 新操作已取代，当前 operationId 为 "two"
      client.setQueryData(interactionKey("like", "a", "p"), {
        operationId: "two",
        value: { liked: false, favorited: false, likeCount: 5, favoriteCount: 0 },
        previous: LIKE_BASE,
        status: "pending",
      });
      // 旧 UNKNOWN 的校准被 operationId 守卫拒绝：不移除新操作的覆盖
      calibrateInteraction(client, "like", "a", "p", "one", LIKE_BASE);
      expect(client.getQueryData(interactionKey("like", "a", "p"))).not.toBeNull();
      expect(readInteraction(client, "like", "a", "p", LIKE_BASE)).toEqual({
        liked: false,
        favorited: false,
        likeCount: 5,
        favoriteCount: 0,
        pending: true,
        status: "pending",
      });
    });

    it("forces a server-value cleanup on timeout without judging the operation failed", () => {
      const client = new QueryClient();
      const serverValue = { liked: true, favorited: false, likeCount: 6, favoriteCount: 0 };
      beginInteraction(client, "like", "a", "p", LIKE_BASE, "op");
      markUnknownInteraction(client, "like", "a", "p", "op", { unknownAt: 0 });
      calibrateInteraction(client, "like", "a", "p", "op", serverValue, { expired: true });
      // 超时强制以服务端为准清理：基础缓存承载权威值，临时覆盖移除，pending=false
      expect(client.getQueryData<InteractionValue>(interactionBaseKey("a", "p"))).toEqual(serverValue);
      expect(client.getQueryData(interactionKey("like", "a", "p"))).toBeNull();
      expect(readInteraction(client, "like", "a", "p", serverValue)).toEqual({ ...serverValue, pending: false, status: "settled" });
    });

    it("does not write the optimistic value to the base cache on timeout when no server value is available", () => {
      const client = new QueryClient();
      // 基础缓存缺失：超时清理没有服务端值可依据，仅移除临时覆盖，
      // 不把冻结的乐观值当权威写回基础缓存（违反"以服务端为准"）。
      beginInteraction(client, "like", "a", "p", LIKE_BASE, "op");
      markUnknownInteraction(client, "like", "a", "p", "op", { unknownAt: 0 });
      const cleared = calibrateInteraction(client, "like", "a", "p", "op", null, { expired: true });
      expect(cleared).toBe(true);
      // 临时覆盖移除，进入无覆盖状态
      expect(client.getQueryData(interactionKey("like", "a", "p"))).toBeNull();
      // 关键：基础缓存未被乐观值污染，保持缺失——后续基础查询自然回填
      expect(client.getQueryData(interactionBaseKey("a", "p"))).toBeUndefined();
    });

    it("does not accept a takeover operation id when the current overlay was settled away", () => {
      const client = new QueryClient();
      const applied = { liked: true, favorited: false, likeCount: 6, favoriteCount: 0 };
      beginInteraction(client, "like", "a", "p", LIKE_BASE, "op");
      // 未经 UNKNOWN 直接 settle：覆盖移除，新操作正常开始
      settleInteraction(client, "like", "a", "p", "op", applied);
      expect(beginInteraction(client, "like", "a", "p", applied, "two")).toBe(true);
    });
  });
});
