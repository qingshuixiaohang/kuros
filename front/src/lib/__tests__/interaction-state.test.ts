import { describe, expect, it } from "vitest";
import { QueryClient } from "@tanstack/react-query";
import { beginInteraction, confirmInteraction, interactionKey, readInteraction } from "../interaction-state";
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
    });
    // 收藏尚未开始，读取回退到 base
    expect(readInteraction(client, "favorite", "user-a", "post-a", FAVORITE_BASE)).toEqual({
      liked: false,
      favorited: false,
      likeCount: 5,
      favoriteCount: 3,
      pending: false,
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
    expect(readInteraction(client, "favorite", "a", "p", FAVORITE_BASE)).toEqual({
      liked: false,
      favorited: true,
      likeCount: 5,
      favoriteCount: 9,
      pending: false,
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
      pending: true,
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
    });
  });
});
