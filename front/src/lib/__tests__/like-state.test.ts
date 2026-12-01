import { describe, expect, it } from "vitest";
import { QueryClient } from "@tanstack/react-query";
import { beginLike, confirmLike, readLike, settleLike } from "../like-state";

describe("shared like state", () => {
  it("immediately overlays the selected state and count across readers", () => {
    const client = new QueryClient();
    beginLike(client, "user-a", "post-a", { liked: false, likeCount: 5 }, "op-1");
    expect(readLike(client, "user-a", "post-a", { liked: false, likeCount: 5 })).toEqual({ liked: true, likeCount: 6, pending: true, status: "pending" });
  });
  it("isolates users and prevents a second operation until a terminal result", () => {
    const client = new QueryClient();
    expect(beginLike(client, "a", "p", { liked: false, likeCount: 5 }, "one")).toBe(true);
    expect(beginLike(client, "a", "p", { liked: true, likeCount: 6 }, "two")).toBe(false);
    expect(readLike(client, "b", "p", { liked: false, likeCount: 5 })).toEqual({ liked: false, likeCount: 5, pending: false, status: "settled" });
  });
  it("keeps the authoritative result over stale ordinary reads", () => {
    const client = new QueryClient();
    beginLike(client, "a", "p", { liked: false, likeCount: 5 }, "one");
    confirmLike(client, "a", "p", "one", { liked: true, likeCount: 9 });
    // confirmed：APPLIED 权威值覆盖临时值，但临时覆盖仍保留防闪回，pending 仍为 true
    expect(readLike(client, "a", "p", { liked: false, likeCount: 5 })).toEqual({ liked: true, likeCount: 9, pending: true, status: "confirmed" });
  });
  it("settles to a terminal state after APPLIED direct-write", () => {
    const client = new QueryClient();
    beginLike(client, "a", "p", { liked: false, likeCount: 5 }, "one");
    confirmLike(client, "a", "p", "one", { liked: true, likeCount: 9 });
    settleLike(client, "a", "p", "one", { liked: true, likeCount: 9 });
    // settled：临时覆盖移除，读取回退到基础缓存权威值，pending=false，新操作可开始
    expect(readLike(client, "a", "p", { liked: true, likeCount: 9 })).toEqual({ liked: true, likeCount: 9, pending: false, status: "settled" });
    expect(beginLike(client, "a", "p", { liked: true, likeCount: 9 }, "two")).toBe(true);
  });
});
