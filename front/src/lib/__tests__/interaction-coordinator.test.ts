import { afterEach, beforeEach, describe, expect, it, vi, type Mock } from "vitest";
import { QueryClient } from "@tanstack/react-query";
import { InteractionCoordinator } from "../interaction-coordinator";
import { interactionBaseKey, interactionKey, readInteraction, type InteractionValue } from "../interaction-state";
import { ApiError, type InteractionOperationResult } from "../api";

const BASE: InteractionValue = { liked: false, favorited: false, likeCount: 5, favoriteCount: 0 };

type Transport = {
  submit: (id: string, postId: string, liked: boolean, signal: AbortSignal) => Promise<unknown>;
  query: (id: string, signal: AbortSignal) => Promise<InteractionOperationResult>;
};

/** Transport 的 mock 形态：可访问 .mock 断言调用次数与入参。 */
type MockedTransport = { submit: Mock<Transport["submit"]>; query: Mock<Transport["query"]> };

describe("favorite operation confirmation", () => {
  it("keeps an accepted favorite operation until MySQL confirms it", async () => {
    const client = new QueryClient();
    const api: Transport = {
      submit: vi.fn().mockResolvedValue(undefined),
      query: vi.fn().mockResolvedValue({
        status: "APPLIED",
        state: { postId: "p", liked: false, favorited: true, likeCount: 5, favoriteCount: 7 },
      }),
    };
    const coordinator = new InteractionCoordinator(client, "favorite", "a", api, { getItem: () => null, setItem: () => {} }, []);
    const applied = { liked: false, favorited: true, likeCount: 5, favoriteCount: 7 };
    coordinator.start("p", BASE, "op");
    // 点击后即时反馈：favorited 立即翻转，pending=true
    expect(readInteraction(client, "favorite", "a", "p", BASE)).toEqual({
      liked: false,
      favorited: true,
      likeCount: 5,
      favoriteCount: 1,
      pending: true,
      status: "pending",
    });
    await coordinator.wait("p");
    // 确认后用 APPLIED 权威数据（favoriteCount=7）直写基础缓存，临时覆盖移除
    expect(client.getQueryData<InteractionValue>(interactionBaseKey("a", "p"))).toMatchObject(applied);
    // settled 后用户可见状态以基础缓存（APPLIED 权威值）为准，无待确认
    expect(readInteraction(client, "favorite", "a", "p", applied)).toEqual({ ...applied, pending: false, status: "settled" });
    expect(api.submit).toHaveBeenCalledWith("op", "p", true, expect.any(AbortSignal));
  });

  it("submits the favorite operation with the caller-supplied operation id", async () => {
    const client = new QueryClient();
    const api: Transport = {
      submit: vi.fn().mockResolvedValue(undefined),
      query: vi.fn().mockResolvedValue({ status: "APPLIED", state: { postId: "p", liked: false, favorited: false, likeCount: 5, favoriteCount: 0 } }),
    };
    const coordinator = new InteractionCoordinator(client, "favorite", "a", api, { getItem: () => null, setItem: () => {} }, []);
    coordinator.start("p", BASE, "fav-op-123");
    await coordinator.wait("p");
    expect(api.submit).toHaveBeenCalledWith("fav-op-123", "p", true, expect.any(AbortSignal));
  });

  it("sends an unfavorite with liked=false meaning removed", async () => {
    const client = new QueryClient();
    const starting: InteractionValue = { liked: false, favorited: true, likeCount: 5, favoriteCount: 4 };
    const api: Transport = {
      submit: vi.fn().mockResolvedValue(undefined),
      query: vi.fn().mockResolvedValue({ status: "APPLIED", state: { postId: "p", liked: false, favorited: false, likeCount: 5, favoriteCount: 3 } }),
    };
    const coordinator = new InteractionCoordinator(client, "favorite", "a", api, { getItem: () => null, setItem: () => {} }, []);
    coordinator.start("p", starting, "op");
    await coordinator.wait("p");
    // 收藏态为 true → 取消收藏提交 removed=false（与点赞语义一致：目标态布尔值）
    expect(api.submit).toHaveBeenCalledWith("op", "p", false, expect.any(AbortSignal));
  });
});

describe("like and favorite record isolation", () => {
  it("does not let a favorite confirmation mutate the like record", async () => {
    const client = new QueryClient();
    const api: Transport = {
      submit: vi.fn().mockResolvedValue(undefined),
      query: vi.fn().mockResolvedValue({
        status: "APPLIED",
        state: { postId: "p", liked: false, favorited: true, likeCount: 5, favoriteCount: 9 },
      }),
    };
    const favoriteCoordinator = new InteractionCoordinator(client, "favorite", "a", api, { getItem: () => null, setItem: () => {} }, []);
    favoriteCoordinator.start("p", BASE, "fav-op");
    await favoriteCoordinator.wait("p");

    // 点赞记录未被收藏操作触碰，仍回退到 base
    expect(readInteraction(client, "like", "a", "p", BASE)).toEqual({
      liked: false,
      favorited: false,
      likeCount: 5,
      favoriteCount: 0,
      pending: false,
      status: "settled",
    });
  });

  it("runs like and favorite confirmations on independent coordinators without cross-talk", async () => {
    const client = new QueryClient();
    const likeApi: Transport = {
      submit: vi.fn().mockResolvedValue(undefined),
      query: vi.fn().mockResolvedValue({ status: "APPLIED", state: { postId: "p", liked: true, favorited: false, likeCount: 8, favoriteCount: 0 } }),
    };
    const favApi: Transport = {
      submit: vi.fn().mockResolvedValue(undefined),
      query: vi.fn().mockResolvedValue({ status: "APPLIED", state: { postId: "p", liked: false, favorited: true, likeCount: 5, favoriteCount: 9 } }),
    };
    const like = new InteractionCoordinator(client, "like", "a", likeApi, { getItem: () => null, setItem: () => {} }, []);
    const fav = new InteractionCoordinator(client, "favorite", "a", favApi, { getItem: () => null, setItem: () => {} }, []);
    like.start("p", BASE, "like-op");
    fav.start("p", BASE, "fav-op");
    await like.wait("p");
    await fav.wait("p");
    // 两类互动各自 settle 后合并进同一份基础缓存：点赞字段与收藏字段互不污染
    expect(client.getQueryData<InteractionValue>(interactionBaseKey("a", "p"))).toEqual({
      liked: true,
      favorited: true,
      likeCount: 8,
      favoriteCount: 9,
    });
    // 两类互动的临时覆盖都已移除，用户可见状态以基础缓存为准
    expect(client.getQueryData(["interaction-operation-like", "a", "p"])).toBeNull();
    expect(client.getQueryData(["interaction-operation-favorite", "a", "p"])).toBeNull();
  });
});

describe("favorite rejection path", () => {
  it("rolls back an explicitly rejected first submission", async () => {
    const client = new QueryClient();
    const api: Transport = {
      submit: vi.fn().mockRejectedValue(new ApiError(503, "INTERACTION_NOT_ACCEPTED")),
      query: vi.fn(),
    };
    const onRejected = vi.fn();
    const coordinator = new InteractionCoordinator(client, "favorite", "a", api, { getItem: () => null, setItem: () => {} }, [], onRejected);
    coordinator.start("p", BASE, "op");
    await coordinator.wait("p");
    expect(readInteraction(client, "favorite", "a", "p", BASE)).toEqual({ ...BASE, pending: false, status: "settled" });
    expect(api.query).not.toHaveBeenCalled();
    expect(onRejected).toHaveBeenCalledTimes(1);
  });

  it("does not send an operation whose ID cannot be saved for recovery", async () => {
    const client = new QueryClient();
    const api: Transport = { submit: vi.fn(), query: vi.fn() };
    const coordinator = new InteractionCoordinator(
      client,
      "favorite",
      "a",
      api,
      {
        getItem: () => null,
        setItem: () => {
          throw new Error("quota");
        },
      },
      [],
    );
    expect(coordinator.start("p", BASE, "op")).toBe(false);
    expect(api.submit).not.toHaveBeenCalled();
    expect(readInteraction(client, "favorite", "a", "p", BASE)).toEqual({ ...BASE, pending: false, status: "settled" });
  });
});

describe("APPLIED direct-write cleanup (ticket #213)", () => {
  it("writes the APPLIED authoritative data to the base cache after confirmation", async () => {
    const client = new QueryClient();
    const api: Transport = {
      submit: vi.fn().mockResolvedValue(undefined),
      query: vi.fn().mockResolvedValue({
        status: "APPLIED",
        state: { postId: "p", liked: false, favorited: true, likeCount: 5, favoriteCount: 7 },
      }),
    };
    const coordinator = new InteractionCoordinator(client, "favorite", "a", api, { getItem: () => null, setItem: () => {} }, []);
    coordinator.start("p", BASE, "op");
    await coordinator.wait("p");
    // 确认后用 APPLIED 权威数据直写 post-interactions 基础缓存（含 postId，与 PostInteraction 形状一致）
    expect(client.getQueryData<InteractionValue>(interactionBaseKey("a", "p"))).toEqual({
      postId: "p",
      liked: false,
      favorited: true,
      likeCount: 5,
      favoriteCount: 7,
    });
  });

  it("removes the temporary overlay after settling", async () => {
    const client = new QueryClient();
    const api: Transport = {
      submit: vi.fn().mockResolvedValue(undefined),
      query: vi.fn().mockResolvedValue({ status: "APPLIED", state: { postId: "p", liked: false, favorited: true, likeCount: 5, favoriteCount: 7 } }),
    };
    const coordinator = new InteractionCoordinator(client, "favorite", "a", api, { getItem: () => null, setItem: () => {} }, []);
    const applied = { liked: false, favorited: true, likeCount: 5, favoriteCount: 7 };
    coordinator.start("p", BASE, "op");
    await coordinator.wait("p");
    // settled 终态：临时覆盖移除，用户可见状态以基础缓存权威数据为准
    expect(client.getQueryData(["interaction-operation-favorite", "a", "p"])).toBeNull();
    expect(readInteraction(client, "favorite", "a", "p", applied)).toEqual({ ...applied, pending: false, status: "settled" });
  });

  it("does not trigger a refetch of post-interactions after confirmation", async () => {
    const client = new QueryClient();
    const invalidateQueries = vi.fn();
    client.invalidateQueries = invalidateQueries;
    const api: Transport = {
      submit: vi.fn().mockResolvedValue(undefined),
      query: vi.fn().mockResolvedValue({ status: "APPLIED", state: { postId: "p", liked: false, favorited: true, likeCount: 5, favoriteCount: 7 } }),
    };
    const coordinator = new InteractionCoordinator(client, "favorite", "a", api, { getItem: () => null, setItem: () => {} }, []);
    coordinator.start("p", BASE, "op");
    await coordinator.wait("p");
    // 移除 refetch 路径：确认后不触发任何查询失效，消除读到 Redis 旧数据的窗口
    expect(invalidateQueries).not.toHaveBeenCalled();
  });

  it("only merges the confirmed kind into the base cache, preserving the other kind's fields", async () => {
    const client = new QueryClient();
    // 基础缓存已有点赞权威值，收藏确认只更新收藏字段
    client.setQueryData<InteractionValue>(interactionBaseKey("a", "p"), { liked: true, favorited: false, likeCount: 9, favoriteCount: 0 });
    const api: Transport = {
      submit: vi.fn().mockResolvedValue(undefined),
      query: vi.fn().mockResolvedValue({ status: "APPLIED", state: { postId: "p", liked: false, favorited: true, likeCount: 5, favoriteCount: 4 } }),
    };
    const coordinator = new InteractionCoordinator(client, "favorite", "a", api, { getItem: () => null, setItem: () => {} }, []);
    coordinator.start("p", { liked: true, favorited: false, likeCount: 9, favoriteCount: 0 }, "op");
    await coordinator.wait("p");
    // 点赞字段保持基础缓存原值，收藏字段写入 APPLIED 权威值
    expect(client.getQueryData<InteractionValue>(interactionBaseKey("a", "p"))).toEqual({ liked: true, favorited: true, likeCount: 9, favoriteCount: 4 });
  });
});

describe("UNKNOWN degraded state (ticket #214)", () => {
  beforeEach(() => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
  });
  afterEach(() => {
    vi.useRealTimers();
  });

  it("enters UNKNOWN and stops polling once the confirmation budget is exhausted", async () => {
    const client = new QueryClient();
    // 确认接口始终返回 UNKNOWN：预算耗尽后应降级，不再无限重试
    const api: MockedTransport = { submit: vi.fn().mockResolvedValue(undefined), query: vi.fn().mockResolvedValue({ status: "UNKNOWN" }) };
    const coordinator = new InteractionCoordinator(client, "like", "a", api, { getItem: () => null, setItem: () => {} }, [10, 20, 30], () => {});
    coordinator.start("p", BASE, "op");
    await vi.waitFor(() => expect(readInteraction(client, "like", "a", "p", BASE).pending).toBe(true));
    // 跑完 3 轮预算，停止轮询
    await coordinator.wait("p");
    const status = (client.getQueryData(interactionKey("like", "a", "p")) as { status: string } | null)?.status;
    expect(status).toBe("unknown");
    // 冻结：临时覆盖保留用户点击的值
    expect(readInteraction(client, "like", "a", "p", BASE)).toEqual({
      liked: true,
      favorited: false,
      likeCount: 6,
      favoriteCount: 0,
      pending: true,
      status: "unknown",
    });
    // 预算耗尽后不再发起确认请求
    const queryCalls = api.query.mock.calls.length;
    coordinator.resume();
    await new Promise((resolve) => setTimeout(resolve, 0));
    expect(api.query.mock.calls.length).toBe(queryCalls);
  });

  it("forces a server-value cleanup on timeout without judging the operation failed", async () => {
    const client = new QueryClient();
    const serverValue: InteractionValue = { liked: true, favorited: false, likeCount: 6, favoriteCount: 0 };
    client.setQueryData<InteractionValue>(interactionBaseKey("a", "p"), serverValue);
    const api: Transport = { submit: vi.fn().mockResolvedValue(undefined), query: vi.fn().mockResolvedValue({ status: "UNKNOWN" }) };
    const onRejected = vi.fn();
    // 预算一轮、保留时长 50ms
    const coordinator = new InteractionCoordinator(client, "like", "a", api, { getItem: () => null, setItem: () => {} }, [10], onRejected, 50);
    coordinator.start("p", BASE, "op");
    await coordinator.wait("p");
    expect((client.getQueryData(interactionKey("like", "a", "p")) as { status: string } | null)?.status).toBe("unknown");
    // 保留窗口超时：以服务端为准清理，不判失败、不提示用户
    await new Promise((resolve) => setTimeout(resolve, 80));
    expect(client.getQueryData(interactionKey("like", "a", "p"))).toBeNull();
    expect(client.getQueryData<InteractionValue>(interactionBaseKey("a", "p"))).toEqual(serverValue);
    expect(readInteraction(client, "like", "a", "p", serverValue)).toEqual({ ...serverValue, pending: false, status: "settled" });
    expect(onRejected).not.toHaveBeenCalled();
  });

  it("timeout cleanup with no base cache removes the overlay without writing the optimistic value", async () => {
    const client = new QueryClient();
    // 基础缓存缺失：确认接口始终返回 UNKNOWN，预算耗尽进入 UNKNOWN；
    // 保留超时清理时没有服务端值可依据，仅移除覆盖、不写乐观值到基础缓存。
    const api: Transport = { submit: vi.fn().mockResolvedValue(undefined), query: vi.fn().mockResolvedValue({ status: "UNKNOWN" }) };
    const onRejected = vi.fn();
    const coordinator = new InteractionCoordinator(client, "like", "a", api, { getItem: () => null, setItem: () => {} }, [10], onRejected, 50);
    coordinator.start("p", BASE, "op");
    await coordinator.wait("p");
    expect((client.getQueryData(interactionKey("like", "a", "p")) as { status: string } | null)?.status).toBe("unknown");
    // 冻结的乐观值为点赞后的 likeCount=6，但基础缓存此前缺失
    expect(client.getQueryData(interactionBaseKey("a", "p"))).toBeUndefined();
    // 保留窗口超时：以服务端为准清理，但无服务端值——仅移除覆盖，不写乐观值
    await new Promise((resolve) => setTimeout(resolve, 80));
    expect(client.getQueryData(interactionKey("like", "a", "p"))).toBeNull();
    expect(client.getQueryData(interactionBaseKey("a", "p"))).toBeUndefined();
    expect(onRejected).not.toHaveBeenCalled();
  });

  it("calibrates to settled when a base read matches the frozen overlay", async () => {
    const client = new QueryClient();
    // 基础查询带回与临时状态一致的服务端值
    const api: Transport = { submit: vi.fn().mockResolvedValue(undefined), query: vi.fn().mockResolvedValue({ status: "UNKNOWN" }) };
    const coordinator = new InteractionCoordinator(client, "like", "a", api, { getItem: () => null, setItem: () => {} }, [10], () => {}, 10_000);
    coordinator.start("p", BASE, "op");
    await coordinator.wait("p");
    expect((client.getQueryData(interactionKey("like", "a", "p")) as { status: string } | null)?.status).toBe("unknown");
    // 用户刷新触发基础查询，服务端值与临时覆盖一致
    const serverValue: InteractionValue = { liked: true, favorited: false, likeCount: 6, favoriteCount: 0 };
    client.setQueryData<InteractionValue>(interactionBaseKey("a", "p"), serverValue);
    await client.getQueryCache().notify({
      type: "updated",
      query: client.getQueryCache().find({ queryKey: interactionBaseKey("a", "p") })!,
      action: { type: "success", data: serverValue } as never,
    });
    expect(client.getQueryData(interactionKey("like", "a", "p"))).toBeNull();
    expect(readInteraction(client, "like", "a", "p", serverValue)).toEqual({ ...serverValue, pending: false, status: "settled" });
  });

  it("cleans up with the server value when a base read disagrees with the frozen overlay", async () => {
    const client = new QueryClient();
    const api: Transport = { submit: vi.fn().mockResolvedValue(undefined), query: vi.fn().mockResolvedValue({ status: "UNKNOWN" }) };
    const coordinator = new InteractionCoordinator(client, "like", "a", api, { getItem: () => null, setItem: () => {} }, [10], () => {}, 10_000);
    coordinator.start("p", BASE, "op");
    await coordinator.wait("p");
    expect((client.getQueryData(interactionKey("like", "a", "p")) as { status: string } | null)?.status).toBe("unknown");
    // 服务端权威值与本地乐观值不一致：以服务端为准清理
    const serverValue: InteractionValue = { liked: false, favorited: false, likeCount: 5, favoriteCount: 0 };
    client.setQueryData<InteractionValue>(interactionBaseKey("a", "p"), serverValue);
    await client.getQueryCache().notify({
      type: "updated",
      query: client.getQueryCache().find({ queryKey: interactionBaseKey("a", "p") })!,
      action: { type: "success", data: serverValue } as never,
    });
    expect(client.getQueryData(interactionKey("like", "a", "p"))).toBeNull();
    expect(client.getQueryData<InteractionValue>(interactionBaseKey("a", "p"))).toEqual(serverValue);
  });

  it("lets a new operation take over the UNKNOWN state", async () => {
    const client = new QueryClient();
    const api: MockedTransport = { submit: vi.fn().mockResolvedValue(undefined), query: vi.fn().mockResolvedValue({ status: "UNKNOWN" }) };
    const coordinator = new InteractionCoordinator(client, "like", "a", api, { getItem: () => null, setItem: () => {} }, [10], () => {}, 10_000);
    coordinator.start("p", BASE, "op-one");
    await coordinator.wait("p");
    expect((client.getQueryData(interactionKey("like", "a", "p")) as { status: string } | null)?.status).toBe("unknown");
    // UNKNOWN 状态下用户继续操作：新操作直接写入新值、新 operationId
    expect(coordinator.start("p", BASE, "op-two")).toBe(true);
    const operation = client.getQueryData<{ operationId: string; status: string }>(interactionKey("like", "a", "p"));
    expect(operation?.operationId).toBe("op-two");
    expect(operation?.status).toBe("pending");
    // 新操作被提交，旧 UNKNOWN 记录不再参与覆盖守卫
    await coordinator.wait("p");
    expect(api.submit.mock.calls.some((call) => call[0] === "op-two")).toBe(true);
  });

  it("keeps UNKNOWN records out of focus-resume so the budget is not silently re-spent", async () => {
    const client = new QueryClient();
    const api: MockedTransport = { submit: vi.fn().mockResolvedValue(undefined), query: vi.fn().mockResolvedValue({ status: "UNKNOWN" }) };
    const coordinator = new InteractionCoordinator(client, "like", "a", api, { getItem: () => null, setItem: () => {} }, [10], () => {}, 10_000);
    coordinator.start("p", BASE, "op");
    await coordinator.wait("p");
    expect((client.getQueryData(interactionKey("like", "a", "p")) as { status: string } | null)?.status).toBe("unknown");
    const queryCalls = api.query.mock.calls.length;
    coordinator.resume();
    await new Promise((resolve) => setTimeout(resolve, 0));
    expect(api.query.mock.calls.length).toBe(queryCalls);
  });
});
