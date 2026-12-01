import { describe, expect, it, vi } from "vitest";
import { QueryClient } from "@tanstack/react-query";
import { LikeCoordinator } from "../like-coordinator";
import { readLike } from "../like-state";

describe("like confirmation", () => {
  it("keeps an accepted operation until MySQL confirms it", async () => {
    const client = new QueryClient();
    const api = {
      submit: vi.fn().mockResolvedValue(undefined),
      query: vi.fn().mockResolvedValue({ status: "APPLIED", state: { postId: "p", liked: true, likeCount: 7, favoriteCount: 0, favorited: false } }),
    };
    const storage = { getItem: () => null, setItem: () => {} };
    const coordinator = new LikeCoordinator(client, "a", api, storage, []);
    coordinator.start("p", { liked: false, likeCount: 5 }, "op");
    expect(readLike(client, "a", "p", { liked: false, likeCount: 5 })).toEqual({ liked: true, likeCount: 6, pending: true, status: "pending" });
    await coordinator.wait("p");
    // settled：APPLIED 权威数据直写基础缓存，临时覆盖移除，以服务端数据为准
    expect(client.getQueryData(["post-interactions", "p", "a"])).toMatchObject({ liked: true, likeCount: 7 });
    expect(readLike(client, "a", "p", { liked: true, likeCount: 7 })).toEqual({ liked: true, likeCount: 7, pending: false, status: "settled" });
    expect(api.submit).toHaveBeenCalledWith("op", "p", true, expect.any(AbortSignal));
  });
});

it("freezes an unknown delivery as UNKNOWN after the budget is spent instead of re-submitting", async () => {
  const client = new QueryClient();
  const { ApiError } = await import("../api");
  const api = {
    submit: vi.fn().mockRejectedValueOnce(new Error("timeout")).mockRejectedValueOnce(new ApiError(503, "INTERACTION_NOT_ACCEPTED")),
    query: vi.fn().mockResolvedValue({ status: "UNKNOWN" }),
  };
  const coordinator = new LikeCoordinator(client, "a", api, { getItem: () => null, setItem: () => {} }, []);
  coordinator.start("p", { liked: false, likeCount: 5 }, "op");
  await coordinator.wait("p");
  coordinator.resume();
  await coordinator.wait("p");
  // 工单 #214：预算耗尽进入 UNKNOWN，临时覆盖冻结，resume 不再重新提交——
  // 不再无限重试，操作保持 pending（确认中语义）等待基础查询校准或超时清理。
  expect(readLike(client, "a", "p", { liked: false, likeCount: 5 }).pending).toBe(true);
  expect(api.submit.mock.calls.map((call) => call[0])).toEqual(["op"]);
});

it("restores an accepted pending operation after refresh and does not submit again", async () => {
  const memory = new Map<string, string>();
  const storage = {
    getItem: (key: string) => memory.get(key) ?? null,
    setItem: (key: string, value: string) => {
      memory.set(key, value);
    },
  };
  const api = { submit: vi.fn().mockResolvedValue(undefined), query: vi.fn().mockResolvedValue({ status: "UNKNOWN" }) };
  const first = new LikeCoordinator(new QueryClient(), "a", api, storage, []);
  first.start("p", { liked: false, likeCount: 5 }, "op");
  await first.wait("p");
  first.stop();
  const client = new QueryClient();
  const second = new LikeCoordinator(client, "a", api, storage, []);
  second.restore();
  await second.wait("p");
  expect(readLike(client, "a", "p", { liked: false, likeCount: 5 })).toEqual({ liked: true, likeCount: 6, pending: true, status: "unknown" });
  expect(api.submit).toHaveBeenCalledTimes(1);
  const other = new QueryClient();
  new LikeCoordinator(other, "b", api, storage, []).restore();
  expect(readLike(other, "b", "p", { liked: false, likeCount: 5 }).pending).toBe(false);
});

it("rolls back an explicitly rejected first submission", async () => {
  const { ApiError } = await import("../api");
  const client = new QueryClient();
  const api = { submit: vi.fn().mockRejectedValue(new ApiError(503, "INTERACTION_NOT_ACCEPTED")), query: vi.fn() };
  const coordinator = new LikeCoordinator(client, "a", api, { getItem: () => null, setItem: () => {} }, []);
  coordinator.start("p", { liked: false, likeCount: 5 }, "op");
  await coordinator.wait("p");
  expect(readLike(client, "a", "p", { liked: false, likeCount: 5 })).toEqual({ liked: false, likeCount: 5, pending: false, status: "settled" });
  expect(api.query).not.toHaveBeenCalled();
});

it("ignores an in-flight stale read after an operation begins", async () => {
  const client = new QueryClient();
  let finish!: (value: { liked: boolean; likeCount: number }) => void;
  const old = client
    .fetchQuery({
      queryKey: ["post-interactions", "p", "a"],
      queryFn: () =>
        new Promise<{ liked: boolean; likeCount: number }>((resolve) => {
          finish = resolve;
        }),
    })
    .catch(() => undefined);
  const api = { submit: vi.fn().mockResolvedValue(undefined), query: vi.fn().mockResolvedValue({ status: "UNKNOWN" }) };
  const coordinator = new LikeCoordinator(client, "a", api, { getItem: () => null, setItem: () => {} }, []);
  coordinator.start("p", { liked: false, likeCount: 5 }, "op");
  finish({ liked: false, likeCount: 5 });
  await old;
  await coordinator.wait("p");
  expect(client.getQueryData(["post-interactions", "p", "a"])).toBeUndefined();
  expect(readLike(client, "a", "p", { liked: false, likeCount: 5 })).toEqual({ liked: true, likeCount: 6, pending: true, status: "unknown" });
});

it("settles on the first APPLIED and does not keep reconciling a terminal operation", async () => {
  const client = new QueryClient();
  const api = {
    submit: vi.fn().mockResolvedValue(undefined),
    query: vi
      .fn()
      .mockResolvedValueOnce({ status: "APPLIED", state: { postId: "p", liked: true, likeCount: 6 } })
      .mockResolvedValueOnce({ status: "APPLIED", state: { postId: "p", liked: true, likeCount: 8 } }),
  };
  const coordinator = new LikeCoordinator(client, "a", api, { getItem: () => null, setItem: () => {} }, []);
  coordinator.start("p", { liked: false, likeCount: 5 }, "op");
  await coordinator.wait("p");
  // settled 是终态：记录被移除，resume 不再对已 settled 的操作重复确认
  coordinator.resume();
  await coordinator.wait("p");
  expect(readLike(client, "a", "p", { liked: true, likeCount: 6 })).toEqual({ liked: true, likeCount: 6, pending: false, status: "settled" });
  expect(api.query).toHaveBeenCalledTimes(1);
});

it("does not send an operation whose ID cannot be saved for recovery", async () => {
  const client = new QueryClient();
  const api = { submit: vi.fn(), query: vi.fn() };
  const coordinator = new LikeCoordinator(
    client,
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
  expect(coordinator.start("p", { liked: false, likeCount: 5 }, "op")).toBe(false);
  expect(api.submit).not.toHaveBeenCalled();
  expect(readLike(client, "a", "p", { liked: false, likeCount: 5 })).toEqual({ liked: false, likeCount: 5, pending: false, status: "settled" });
});

it("settles the first operation terminally so a later rejected operation does not revert it", async () => {
  const { ApiError } = await import("../api");
  const client = new QueryClient();
  const api = {
    submit: vi.fn().mockResolvedValueOnce(undefined).mockRejectedValueOnce(new ApiError(503, "INTERACTION_NOT_ACCEPTED")),
    query: vi.fn().mockResolvedValueOnce({ status: "APPLIED", state: { postId: "p", liked: true, likeCount: 6 } }),
  };
  const coordinator = new LikeCoordinator(client, "a", api, { getItem: () => null, setItem: () => {} }, []);
  coordinator.start("p", { liked: false, likeCount: 5 }, "one");
  await coordinator.wait("p");
  // 第一个操作已 settled 终态（基础缓存承载权威值），不再保留可被回退的记录
  coordinator.start("p", { liked: true, likeCount: 6 }, "two");
  await coordinator.wait("p");
  // 第二个操作被拒：基础缓存权威值不被破坏，仍为第一个操作的 APPLIED 值
  expect(client.getQueryData(["post-interactions", "p", "a"])).toMatchObject({ liked: true, likeCount: 6 });
  expect(readLike(client, "a", "p", { liked: true, likeCount: 6 })).toEqual({ liked: true, likeCount: 6, pending: false, status: "settled" });
});

it("ignores an old account response after its coordinator stops", async () => {
  const client = new QueryClient();
  let resolve!: (value: { status: "APPLIED"; state: { postId: string; liked: boolean; likeCount: number } }) => void;
  const api = {
    submit: vi.fn().mockResolvedValue(undefined),
    query: vi.fn().mockImplementation(
      () =>
        new Promise((done) => {
          resolve = done;
        }),
    ),
  };
  const coordinator = new LikeCoordinator(client, "a", api, { getItem: () => null, setItem: () => {} }, []);
  coordinator.start("p", { liked: false, likeCount: 5 }, "op");
  await vi.waitFor(() => expect(api.query).toHaveBeenCalled());
  coordinator.stop();
  resolve({ status: "APPLIED", state: { postId: "p", liked: true, likeCount: 9 } });
  await coordinator.wait("p");
  expect(readLike(client, "a", "p", { liked: false, likeCount: 5 })).toEqual({ liked: true, likeCount: 6, pending: true, status: "pending" });
  expect(readLike(client, "b", "p", { liked: false, likeCount: 5 }).pending).toBe(false);
});
