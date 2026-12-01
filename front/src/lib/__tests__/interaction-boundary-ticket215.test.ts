import { afterEach, beforeEach, describe, expect, it, vi, type Mock } from "vitest";
import { QueryClient } from "@tanstack/react-query";
import { InteractionCoordinator } from "../interaction-coordinator";
import {
  beginInteraction,
  calibrateInteraction,
  confirmInteraction,
  interactionBaseKey,
  interactionKey,
  readInteraction,
  settleInteraction,
  type InteractionValue,
} from "../interaction-state";
import type { InteractionOperationResult } from "../api";

const BASE: InteractionValue = { liked: false, favorited: false, likeCount: 5, favoriteCount: 0 };

type Transport = {
  submit: (id: string, postId: string, target: boolean, signal: AbortSignal) => Promise<unknown>;
  query: (id: string, signal: AbortSignal) => Promise<InteractionOperationResult>;
};
type MockedTransport = { submit: Mock<Transport["submit"]>; query: Mock<Transport["query"]> };

/** 手动控制何时 resolve 的 Promise，用于精确编排乱序响应到达顺序。 */
function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((res) => {
    resolve = res;
  });
  return { promise, resolve };
}

const noStorage = { getItem: () => null, setItem: () => {} };

/** 构造一条 APPLIED 响应（含 postId，与 findOperation 权威快照一致）。 */
function applied(postId: string, liked: boolean, likeCount: number, favorited = false, favoriteCount = 0) {
  return { status: "APPLIED" as const, state: { postId, liked, favorited, likeCount, favoriteCount } };
}

// ---------------------------------------------------------------------------
// 工单 #215：乱序、连续操作与账号切换边界验证
// 核心是验证现有 operationId 匹配 + 后端顺序消息保护足够，不引入 generation。
// ---------------------------------------------------------------------------

describe("ticket #215 提交响应乱序", () => {
  it("同帖第一个操作 submit 未响应时，第二个操作被 pending 互斥拒绝，提交不会乱序", async () => {
    const client = new QueryClient();
    const submitA = deferred<unknown>();
    const api: Transport = { submit: vi.fn(() => submitA.promise), query: vi.fn() };
    const coordinator = new InteractionCoordinator(client, "like", "u", api, noStorage, []);
    expect(coordinator.start("p", BASE, "op-a")).toBe(true);
    // A 的 submit 还 pending：同 kind 同帖 pending 互斥，B 不能开始，从源头消除提交乱序
    expect(coordinator.start("p", BASE, "op-b")).toBe(false);
    expect(api.submit).toHaveBeenCalledTimes(1);
    // A 的响应晚到后正常完成，不影响互斥结论
    submitA.resolve();
    await coordinator.wait("p");
    expect(api.submit).toHaveBeenCalledTimes(1);
  });

  it("跨帖并行提交乱序：第一个 submit 响应晚于第二个到达，前端各自状态不受影响", async () => {
    const client = new QueryClient();
    const submitA = deferred<unknown>();
    const submitB = deferred<unknown>();
    const queryA = deferred<InteractionOperationResult>();
    const queryB = deferred<InteractionOperationResult>();
    const api: Transport = {
      submit: vi.fn((id, postId) => (postId === "p1" ? submitA.promise : submitB.promise)),
      query: vi.fn((id) => (id === "op-a" ? queryA.promise : queryB.promise)),
    };
    const coordinator = new InteractionCoordinator(client, "like", "u", api, noStorage, []);
    coordinator.start("p1", BASE, "op-a");
    coordinator.start("p2", BASE, "op-b");
    // 先让第二个操作（B）的 submit 与确认走完，第一个操作（A）的响应晚到
    submitB.resolve();
    queryB.resolve(applied("p2", true, 6));
    await coordinator.wait("p2");
    expect(client.getQueryData<InteractionValue>(interactionBaseKey("u", "p2"))).toMatchObject({ liked: true, likeCount: 6 });
    // A 的响应晚到，各自独立 settle，互不干扰
    submitA.resolve();
    queryA.resolve(applied("p1", true, 7));
    await coordinator.wait("p1");
    expect(client.getQueryData<InteractionValue>(interactionBaseKey("u", "p1"))).toMatchObject({ liked: true, likeCount: 7 });
    expect(client.getQueryData<InteractionValue>(interactionBaseKey("u", "p2"))).toMatchObject({ liked: true, likeCount: 6 });
  });
});

describe("ticket #215 确认响应乱序（operationId 守卫）", () => {
  it("旧操作的 APPLIED 晚于新操作到达，operationId 守卫阻止覆盖新状态", () => {
    const client = new QueryClient();
    // 新操作已开始（op-new pending），覆盖值为点赞后的乐观值
    beginInteraction(client, "like", "u", "p", BASE, "op-new");
    // 旧操作 op-old 的 APPLIED 响应乱序晚到：operationId 不匹配，守卫整体拒绝
    const staleApplied = { liked: false, favorited: false, likeCount: 5, favoriteCount: 0 };
    confirmInteraction(client, "like", "u", "p", "op-old", staleApplied);
    settleInteraction(client, "like", "u", "p", "op-old", staleApplied);
    // 新操作的值不变，基础缓存未被旧响应污染
    expect(readInteraction(client, "like", "u", "p", BASE)).toEqual({
      liked: true,
      favorited: false,
      likeCount: 6,
      favoriteCount: 0,
      pending: true,
      status: "pending",
    });
    expect(client.getQueryData(interactionBaseKey("u", "p"))).toBeUndefined();
  });

  it("操作 A 的 APPLIED 晚于操作 B 确认完成，A 的响应不覆盖 B 的 settled 结果", () => {
    const client = new QueryClient();
    // 操作 B 先确认完成：APPLIED 落库 + 直写基础缓存 + 进入 settled
    beginInteraction(client, "like", "u", "p", BASE, "op-b");
    const appliedB = { liked: true, favorited: false, likeCount: 8, favoriteCount: 0 };
    confirmInteraction(client, "like", "u", "p", "op-b", appliedB);
    settleInteraction(client, "like", "u", "p", "op-b", appliedB);
    expect(client.getQueryData<InteractionValue>(interactionBaseKey("u", "p"))).toEqual(appliedB);
    // 操作 A 的 APPLIED 响应乱序晚到（A 的 operationId 已不匹配当前覆盖——已被 B 取代/清理）
    const appliedA = { liked: false, favorited: false, likeCount: 5, favoriteCount: 0 };
    confirmInteraction(client, "like", "u", "p", "op-a", appliedA);
    settleInteraction(client, "like", "u", "p", "op-a", appliedA);
    // B 的 settled 权威结果不被 A 的晚到响应覆盖
    expect(client.getQueryData<InteractionValue>(interactionBaseKey("u", "p"))).toEqual(appliedB);
    expect(readInteraction(client, "like", "u", "p", appliedB)).toEqual({ ...appliedB, pending: false, status: "settled" });
  });
});

describe("ticket #215 旧操作清理新状态", () => {
  it("已 settled 的旧操作，其后续 APPLIED 响应不能覆盖新的 pending 操作", () => {
    const client = new QueryClient();
    const appliedOld = { liked: true, favorited: false, likeCount: 7, favoriteCount: 0 };
    // 旧操作 op-old 完整走完 settle，基础缓存承载旧权威值
    beginInteraction(client, "like", "u", "p", BASE, "op-old");
    confirmInteraction(client, "like", "u", "p", "op-old", appliedOld);
    settleInteraction(client, "like", "u", "p", "op-old", appliedOld);
    expect(client.getQueryData<InteractionValue>(interactionBaseKey("u", "p"))).toEqual(appliedOld);
    // 新操作开始（取消点赞），基于旧权威值做乐观翻转
    const newBase = { liked: true, favorited: false, likeCount: 7, favoriteCount: 0 };
    beginInteraction(client, "like", "u", "p", newBase, "op-new");
    // 旧操作 op-old 的 APPLIED 响应晚到（乱序）：operationId 不匹配，守卫拒绝
    confirmInteraction(client, "like", "u", "p", "op-old", appliedOld);
    settleInteraction(client, "like", "u", "p", "op-old", appliedOld);
    // 新操作仍为取消后的乐观值，pending 保持，不被旧响应干扰
    expect(readInteraction(client, "like", "u", "p", newBase)).toEqual({
      liked: false,
      favorited: false,
      likeCount: 6,
      favoriteCount: 0,
      pending: true,
      status: "pending",
    });
  });

  it("新操作取代 UNKNOWN 后，旧 UNKNOWN 的校准不覆盖新操作的 pending 覆盖", () => {
    const client = new QueryClient();
    // 旧操作进入 UNKNOWN（预算耗尽、冻结）
    beginInteraction(client, "like", "u", "p", BASE, "op-old");
    // 手动推进到 unknown 态
    client.setQueryData<{ operationId: string; status: string; value: InteractionValue }>(
      interactionKey("like", "u", "p"),
      { operationId: "op-old", status: "unknown", value: { liked: true, favorited: false, likeCount: 6, favoriteCount: 0 }, previous: BASE },
    );
    // 新操作取代 UNKNOWN：新值、新 operationId、新 pending
    const newBase = { liked: true, favorited: false, likeCount: 6, favoriteCount: 0 };
    expect(beginInteraction(client, "like", "u", "p", newBase, "op-new")).toBe(true);
    // 旧 UNKNOWN 的校准（operationId 不匹配）被守卫拒绝，不移除新操作覆盖
    const calibrated = calibrateInteraction(client, "like", "u", "p", "op-old", BASE);
    expect(calibrated).toBe(false);
    expect(readInteraction(client, "like", "u", "p", newBase)).toEqual({
      liked: false,
      favorited: false,
      likeCount: 5,
      favoriteCount: 0,
      pending: true,
      status: "pending",
    });
  });
});

describe("ticket #215 连续点赞/取消", () => {
  it("连续点赞又取消：界面状态与最后一次操作一致，不被中间操作确认结果干扰", async () => {
    const client = new QueryClient();
    // 模拟中间操作的确认响应（点赞 APPLIED）乱序到达时，不应污染最终取消操作
    const submit1 = deferred<unknown>();
    const submit2 = deferred<unknown>();
    const query1 = deferred<InteractionOperationResult>();
    const query2 = deferred<InteractionOperationResult>();
    const api: Transport = {
      submit: vi.fn((id) => (id === "op-like" ? submit1.promise : submit2.promise)),
      query: vi.fn((id) => (id === "op-like" ? query1.promise : query2.promise)),
    };
    const coordinator = new InteractionCoordinator(client, "like", "u", api, noStorage, []);
    // 第一次操作：点赞（op-like）
    coordinator.start("p", BASE, "op-like");
    submit1.resolve();
    query1.resolve(applied("p", true, 6));
    await coordinator.wait("p");
    // 点赞已 settled，基础缓存承载点赞权威值
    expect(client.getQueryData<InteractionValue>(interactionBaseKey("u", "p"))).toMatchObject({ liked: true, likeCount: 6 });
    // 第二次操作：取消点赞（op-unlike），基于当前基础值乐观翻转
    const likeState: InteractionValue = { liked: true, favorited: false, likeCount: 6, favoriteCount: 0 };
    coordinator.start("p", likeState, "op-unlike");
    expect(readInteraction(client, "like", "u", "p", likeState)).toEqual({
      liked: false,
      favorited: false,
      likeCount: 5,
      favoriteCount: 0,
      pending: true,
      status: "pending",
    });
    // 中间操作（点赞）的 APPLIED 乱序晚到：operationId 不匹配，守卫拒绝
    confirmInteraction(client, "like", "u", "p", "op-like", { liked: true, favorited: false, likeCount: 6, favoriteCount: 0 });
    settleInteraction(client, "like", "u", "p", "op-like", { liked: true, favorited: false, likeCount: 6, favoriteCount: 0 });
    // 取消操作的乐观值保持不变
    expect(readInteraction(client, "like", "u", "p", likeState)).toEqual({
      liked: false,
      favorited: false,
      likeCount: 5,
      favoriteCount: 0,
      pending: true,
      status: "pending",
    });
    // 取消操作正常确认完成，界面与最后一次操作一致
    submit2.resolve();
    query2.resolve(applied("p", false, 5));
    await coordinator.wait("p");
    expect(client.getQueryData<InteractionValue>(interactionBaseKey("u", "p"))).toMatchObject({ liked: false, likeCount: 5 });
    expect(readInteraction(client, "like", "u", "p", { liked: false, favorited: false, likeCount: 5, favoriteCount: 0 })).toEqual({
      liked: false,
      favorited: false,
      likeCount: 5,
      favoriteCount: 0,
      pending: false,
      status: "settled",
    });
  });

  it("连续取消又点赞：界面状态与最后一次操作一致，中间操作确认不干扰", async () => {
    const client = new QueryClient();
    const submit1 = deferred<unknown>();
    const submit2 = deferred<unknown>();
    const query1 = deferred<InteractionOperationResult>();
    const query2 = deferred<InteractionOperationResult>();
    const api: Transport = {
      submit: vi.fn((id) => (id === "op-unlike" ? submit1.promise : submit2.promise)),
      query: vi.fn((id) => (id === "op-unlike" ? query1.promise : query2.promise)),
    };
    const coordinator = new InteractionCoordinator(client, "like", "u", api, noStorage, []);
    // 起始已赞
    const likedState: InteractionValue = { liked: true, favorited: false, likeCount: 6, favoriteCount: 0 };
    // 第一次：取消点赞（op-unlike）
    coordinator.start("p", likedState, "op-unlike");
    submit1.resolve();
    query1.resolve(applied("p", false, 5));
    await coordinator.wait("p");
    expect(client.getQueryData<InteractionValue>(interactionBaseKey("u", "p"))).toMatchObject({ liked: false, likeCount: 5 });
    // 第二次：再次点赞（op-like），基于当前基础值乐观翻转
    const unlikedState: InteractionValue = { liked: false, favorited: false, likeCount: 5, favoriteCount: 0 };
    coordinator.start("p", unlikedState, "op-like");
    expect(readInteraction(client, "like", "u", "p", unlikedState)).toEqual({
      liked: true,
      favorited: false,
      likeCount: 6,
      favoriteCount: 0,
      pending: true,
      status: "pending",
    });
    // 中间操作（取消）的 APPLIED 乱序晚到，守卫拒绝
    confirmInteraction(client, "like", "u", "p", "op-unlike", { liked: false, favorited: false, likeCount: 5, favoriteCount: 0 });
    settleInteraction(client, "like", "u", "p", "op-unlike", { liked: false, favorited: false, likeCount: 5, favoriteCount: 0 });
    expect(readInteraction(client, "like", "u", "p", unlikedState)).toEqual({
      liked: true,
      favorited: false,
      likeCount: 6,
      favoriteCount: 0,
      pending: true,
      status: "pending",
    });
    // 点赞操作确认完成，界面与最后一次操作一致
    submit2.resolve();
    query2.resolve(applied("p", true, 6));
    await coordinator.wait("p");
    expect(client.getQueryData<InteractionValue>(interactionBaseKey("u", "p"))).toMatchObject({ liked: true, likeCount: 6 });
  });

  it("连续操作被 pending 互斥串行化：确认中无法发起下一个同 kind 操作", async () => {
    const client = new QueryClient();
    const submit1 = deferred<unknown>();
    const api: Transport = { submit: vi.fn(() => submit1.promise), query: vi.fn(() => Promise.resolve(applied("p", true, 6))) };
    const coordinator = new InteractionCoordinator(client, "like", "u", api, noStorage, []);
    coordinator.start("p", BASE, "op-1");
    // 确认进行中（submit pending），同 kind 同帖互斥，第二个操作被拒
    expect(coordinator.start("p", BASE, "op-2")).toBe(false);
    submit1.resolve();
    await coordinator.wait("p");
    // 第一个操作 settled 后，新操作可正常发起
    expect(coordinator.start("p", { liked: true, favorited: false, likeCount: 6, favoriteCount: 0 }, "op-2")).toBe(true);
    await coordinator.wait("p");
    expect(client.getQueryData<InteractionValue>(interactionBaseKey("u", "p"))).toMatchObject({ liked: true, likeCount: 6 });
  });
});

describe("ticket #215 账号切换隔离", () => {
  it("缓存 key 含 userId，不同账号的互动记录互不可见", () => {
    const client = new QueryClient();
    // 账号 A 对帖子 p 点赞（临时覆盖）
    beginInteraction(client, "like", "userA", "p", BASE, "op-a");
    expect(readInteraction(client, "like", "userA", "p", BASE)).toEqual({
      liked: true,
      favorited: false,
      likeCount: 6,
      favoriteCount: 0,
      pending: true,
      status: "pending",
    });
    // 账号 B 读取同一帖子：读不到账号 A 的临时覆盖，回退到自己的 base
    expect(readInteraction(client, "like", "userB", "p", BASE)).toEqual({ ...BASE, pending: false, status: "settled" });
    // 账号 A 的临时覆盖键与账号 B 的键不同
    expect(interactionKey("like", "userA", "p")).not.toEqual(interactionKey("like", "userB", "p"));
  });

  it("localStorage 按用户隔离：旧账号的 pending 记录不串入新账号", () => {
    const memory = new Map<string, string>();
    const storage = {
      getItem: (key: string) => memory.get(key) ?? null,
      setItem: (key: string, value: string) => {
        memory.set(key, value);
      },
    };
    const clientA = new QueryClient();
    const clientB = new QueryClient();
    const apiA: Transport = { submit: vi.fn().mockResolvedValue(undefined), query: vi.fn().mockResolvedValue(applied("p", true, 6)) };
    const apiB: Transport = { submit: vi.fn().mockResolvedValue(undefined), query: vi.fn().mockResolvedValue(applied("p", false, 5)) };

    // 账号 A 发起一个操作，确认完成前停止（模拟未确认的 pending）
    const coordA = new InteractionCoordinator(clientA, "like", "userA", apiA, storage, []);
    coordA.start("p", BASE, "op-a-pending");
    coordA.stop();
    const keyA = `kuros-interaction-operations-v1:like:userA`;
    const keyB = `kuros-interaction-operations-v1:like:userB`;
    // 账号 A 的 pending 记录落在账号 A 自己的 key
    expect(memory.has(keyA)).toBe(true);
    expect(memory.has(keyB)).toBe(false);

    // 账号 B 新建协调器并 restore：读不到账号 A 的记录
    const coordB = new InteractionCoordinator(clientB, "like", "userB", apiB, storage, []);
    coordB.restore();
    expect(readInteraction(clientB, "like", "userB", "p", BASE)).toEqual({ ...BASE, pending: false, status: "settled" });
    // 账号 B 未发起任何操作，key 未被写入
    expect(memory.has(keyB)).toBe(false);
  });

  it("账号切换后新账号的协调器不触发旧账号的确认或覆盖", async () => {
    const memory = new Map<string, string>();
    const storage = {
      getItem: (key: string) => memory.get(key) ?? null,
      setItem: (key: string, value: string) => {
        memory.set(key, value);
      },
    };
    const clientA = new QueryClient();
    const clientB = new QueryClient();
    const submitA = deferred<unknown>();
    const apiA: Transport = { submit: vi.fn(() => submitA.promise), query: vi.fn(() => Promise.resolve(applied("p", true, 6))) };
    const apiB: Transport = { submit: vi.fn().mockResolvedValue(undefined), query: vi.fn().mockResolvedValue(applied("p", false, 5)) };

    // 账号 A 的 pending 操作（submit 未响应）
    const coordA = new InteractionCoordinator(clientA, "like", "userA", apiA, storage, []);
    coordA.start("p", BASE, "op-a-stale");
    coordA.stop();

    // 账号 B 的协调器：restore 不应恢复账号 A 的记录，也不应发起任何操作
    const coordB = new InteractionCoordinator(clientB, "like", "userB", apiB, storage, []);
    coordB.restore();
    expect(apiB.submit).not.toHaveBeenCalled();
    expect(apiB.query).not.toHaveBeenCalled();
    expect(readInteraction(clientB, "like", "userB", "p", BASE)).toEqual({ ...BASE, pending: false, status: "settled" });
    // 账号 A 的 pending 操作仍在自己的 key 中，不影响账号 B
    const savedA = JSON.parse(memory.get(`kuros-interaction-operations-v1:like:userA`) ?? "[]");
    expect(savedA.some((r: { postId: string }) => r.postId === "p")).toBe(true);
  });
});

describe("ticket #215 测量验证：收藏确认请求数与 Redis 操作数", () => {
  beforeEach(() => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
  });
  afterEach(() => {
    vi.useRealTimers();
  });

  it("收藏确认请求数有界：1 次 submit + 有限轮操作记录确认，与点赞一致", async () => {
    const client = new QueryClient();
    // 确认接口第 3 轮返回 APPLIED（验证预算内收敛，不无限轮询）
    let queryRounds = 0;
    const api: MockedTransport = {
      submit: vi.fn().mockResolvedValue(undefined),
      query: vi.fn().mockImplementation(() => {
        queryRounds++;
        return Promise.resolve(queryRounds >= 3 ? applied("p", true, 7, true, 4) : { status: "UNKNOWN" });
      }),
    };
    const coordinator = new InteractionCoordinator(client, "favorite", "u", api, noStorage, [10, 20, 30]);
    coordinator.start("p", BASE, "op");
    await vi.waitFor(() => expect(readInteraction(client, "favorite", "u", "p", BASE).pending).toBe(true));
    await coordinator.wait("p");
    // 请求数有界：1 次 submit + 恰好 3 轮操作记录确认（第 3 轮拿到 APPLIED 即收敛）
    expect(api.submit).toHaveBeenCalledTimes(1);
    expect(api.query).toHaveBeenCalledTimes(3);
    expect(queryRounds).toBe(3);
    // 收藏确认用 APPLIED 权威数据直写基础缓存，零 Redis 计数键查询
    expect(client.getQueryData<InteractionValue>(interactionBaseKey("u", "p"))).toMatchObject({ favorited: true, favoriteCount: 4 });
  });

  it("收藏确认与点赞同构：均走 submit + fetchOperation，确认路径一致", async () => {
    const client = new QueryClient();
    const likeApi: MockedTransport = {
      submit: vi.fn().mockResolvedValue(undefined),
      query: vi.fn().mockResolvedValue(applied("p", true, 6)),
    };
    const favApi: MockedTransport = {
      submit: vi.fn().mockResolvedValue(undefined),
      query: vi.fn().mockResolvedValue(applied("p", true, 6, true, 3)),
    };
    const like = new InteractionCoordinator(client, "like", "u", likeApi, noStorage, []);
    const fav = new InteractionCoordinator(client, "favorite", "u", favApi, noStorage, []);
    like.start("p", BASE, "like-op");
    fav.start("p", BASE, "fav-op");
    await like.wait("p");
    await fav.wait("p");
    // 两类互动确认路径一致：均 1 次 submit + 1 轮 fetchOperation，零 Redis 计数键
    expect(likeApi.submit).toHaveBeenCalledTimes(1);
    expect(likeApi.query).toHaveBeenCalledTimes(1);
    expect(favApi.submit).toHaveBeenCalledTimes(1);
    expect(favApi.query).toHaveBeenCalledTimes(1);
  });

  it("预算耗尽时收藏确认仍不触发任何 Redis 计数键读取，进入 UNKNOWN 降级", async () => {
    const client = new QueryClient();
    // Transport 只暴露 submit + query（操作记录确认），不提供 Redis 计数键读取入口
    const api: MockedTransport = {
      submit: vi.fn().mockResolvedValue(undefined),
      query: vi.fn().mockResolvedValue({ status: "UNKNOWN" }),
    };
    const onRejected = vi.fn();
    const coordinator = new InteractionCoordinator(client, "favorite", "u", api, noStorage, [10, 20, 30], onRejected, 60);
    coordinator.start("p", BASE, "op");
    await coordinator.wait("p");
    // 预算耗尽进入 UNKNOWN：3 轮操作记录确认后停止，不判失败、不提示用户、零 Redis
    expect(api.query).toHaveBeenCalledTimes(3);
    expect(api.submit).toHaveBeenCalledTimes(1);
    expect(onRejected).not.toHaveBeenCalled();
    expect((client.getQueryData(interactionKey("favorite", "u", "p")) as { status: string } | null)?.status).toBe("unknown");
  });
});
