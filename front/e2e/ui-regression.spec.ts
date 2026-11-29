import { expect, test, type Page } from "@playwright/test";
import { DETAIL_POST_ID, mockPostDetail } from "./helpers/post-detail-mock";

for (const viewerIsOwner of [true, false]) {
  test(`评论删除按钮与帖主权限一致（${viewerIsOwner ? "帖主" : "评论作者"}）`, async ({ page }) => {
    let deleted = false;
    await mockPostDetail(page, () => (deleted ? 2 : 3));
    const viewerId = viewerIsOwner ? "user-100" : "commenter";
    await page.route("**/api/v1/auth/me", (route) => route.fulfill({ json: { data: { id: viewerId, nickname: "当前用户", role: "USER" } } }));
    await page.route(`**/api/v1/posts/${DETAIL_POST_ID}/comments/comment-1`, (route) => {
      expect(route.request().method()).toBe("DELETE");
      deleted = true;
      return route.fulfill({ status: 204 });
    });
    await page.route(`**/api/v1/posts/${DETAIL_POST_ID}/comments?*`, (route) =>
      route.fulfill({
        json: {
          data: [
            {
              id: "comment-1",
              parentId: null,
              author: { id: "commenter", nickname: "评论作者" },
              content: deleted ? "该评论已删除" : "实战反馈",
              deleted,
              likeCount: 0,
              createdAt: "2026-09-14T10:24:00",
            },
          ],
          meta: { page: 1, pageSize: 20, totalItems: 4, totalPages: 1 },
        },
      }),
    );
    await page.goto(`/guides/${DETAIL_POST_ID}`);
    const comments = page.getByRole("region", { name: "评论区" });
    await expect(page.getByRole("button", { name: "打开账户菜单" })).toBeVisible();
    await expect(comments.getByText("实战反馈")).toBeVisible();
    await expect(comments.getByRole("button", { name: "全部评论3" })).toBeVisible();
    const deleteButton = comments.getByRole("button", { name: "删除", exact: true });
    await expect(deleteButton).toHaveCount(viewerIsOwner ? 1 : 0);
    if (viewerIsOwner) {
      await deleteButton.click();
      await expect(comments.getByText("该评论已删除")).toBeVisible();
      await expect(comments.getByRole("button", { name: "全部评论2" })).toBeVisible();
      await expect(page.getByRole("button", { name: "查看 2 条评论" })).toBeVisible();
      await expect(deleteButton).toHaveCount(0);
    }
  });
}

for (const refreshFails of [false, true]) {
  test(`发表评论后保留详情（${refreshFails ? "计数刷新失败" : "计数更新"}）`, async ({ page }) => {
    let published = false;
    const postPath = `**/api/v1/posts/${DETAIL_POST_ID}`;
    const comment = {
      id: "comment-new",
      parentId: null,
      author: { id: "user-100", nickname: "潮声档案员" },
      content: "发表评论的实战反馈",
      deleted: false,
      likeCount: 0,
      createdAt: "2026-09-14T10:24:00",
    };
    await mockPostDetail(page, () => Number(published));
    if (refreshFails) {
      await page.route(postPath, (route) => (published ? route.fulfill({ status: 503, json: {} }) : route.fallback()));
    }
    await page.route(`${postPath}/comments`, (route) => {
      expect(route.request().method()).toBe("POST");
      published = true;
      return route.fulfill({ json: { data: comment } });
    });
    await page.route(`${postPath}/comments?*`, (route) =>
      route.fulfill({
        json: { data: published ? [comment] : [], meta: { page: 1, pageSize: 20, totalItems: Number(published), totalPages: Number(published) } },
      }),
    );
    await page.goto(`/guides/${DETAIL_POST_ID}`);
    await expect(page.getByRole("button", { name: "打开账户菜单" })).toBeVisible();
    const comments = page.getByRole("region", { name: "评论区" });
    await expect(comments.getByRole("button", { name: "全部评论0" })).toBeVisible();
    await comments.getByRole("textbox", { name: "评论内容" }).fill(comment.content);
    await comments.getByRole("button", { name: "评论", exact: true }).click();
    if (refreshFails) {
      await expect(page.getByText("评论数暂未更新，请稍后刷新页面。")).toBeVisible();
    } else {
      await expect(comments.getByRole("button", { name: "全部评论1" })).toBeVisible();
      await expect(page.getByRole("button", { name: "查看 1 条评论" })).toBeVisible();
    }
    await expect(comments.getByText(comment.content)).toBeVisible();
  });
}

const coreRoutes = ["/", "/guides/10000000-0000-0000-0000-000000000001", "/profile", "/publish"];
// 项目支持的最窄桌面宽度：频道抽屉在此断点接管侧栏，浮层与溢出校验也以此为准。
const narrowDesktopViewport = { width: 768, height: 900 };
const targetViewports = [
  { name: "desktop", width: 1440, height: 1000 },
  { name: "wide-tablet", width: 1280, height: 900 },
  { name: "tablet", width: 1024, height: 900 },
  { name: "narrow-desktop", ...narrowDesktopViewport },
];

function floatingEmojiPicker(page: Page) {
  return page.locator('[data-floating-ui-portal] [role="menu"]', { hasText: "🙂" });
}

for (const route of coreRoutes) {
  for (const viewport of targetViewports) {
    test(`${route} 在 ${viewport.name} 不产生页面级横向滚动`, async ({ page }) => {
      await page.setViewportSize(viewport);
      await page.goto(route);
      const dimensions = await page.evaluate(() => ({
        clientWidth: document.documentElement.clientWidth,
        scrollWidth: document.documentElement.scrollWidth,
      }));
      expect(dimensions.scrollWidth).toBeLessThanOrEqual(dimensions.clientWidth);
    });
  }
}

test("首页和子页面的窄桌面频道抽屉都可用键盘打开并关闭", async ({ page }) => {
  await page.setViewportSize(narrowDesktopViewport);

  for (const path of ["/", "/guides"]) {
    await page.goto(path);

    const openButton = page.getByRole("button", { name: "打开导航" });
    await openButton.focus();
    await page.keyboard.press("Enter");
    await expect(page.locator(".drawer-sidebar")).toBeVisible();
    await expect(page.getByRole("dialog", { name: "社区频道" }).getByRole("button", { name: "关闭导航" })).toBeFocused();
    await page.keyboard.press("Tab");
    await expect.poll(() => page.evaluate(() => Boolean(document.activeElement?.closest(".mobile-drawer")))).toBe(true);
    await page.keyboard.press("Escape");
    await expect(page.locator(".drawer-sidebar")).toBeHidden();
    await expect(openButton).toBeFocused();
  }
});

test("侧栏承载全部频道入口（图鉴/工具箱从顶栏并入后可达）", async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 1000 });
  await page.goto("/");
  const sidebar = page.getByRole("complementary", { name: "社区频道" });
  for (const label of ["推荐", "攻略", "角色图鉴", "声骸图鉴", "同人", "资讯", "工具箱"]) {
    await expect(sidebar.getByRole("link", { name: label })).toBeVisible();
  }
});

test("登录弹窗打开后焦点留在弹窗内，Escape 关闭并恢复触发焦点", async ({ page }) => {
  await page.route("**/api/v1/auth/me", (route) => route.fulfill({ status: 401 }));
  await page.setViewportSize({ width: 1440, height: 1000 });
  await page.goto("/");

  const loginButton = page.getByRole("button", { name: "登录" });
  await loginButton.focus();
  await page.keyboard.press("Enter");
  const dialog = page.getByRole("dialog", { name: "登录鸣潮社区" });
  await expect(dialog).toBeVisible();
  await expect(dialog.getByRole("button", { name: "关闭登录" })).toBeFocused();
  await page.keyboard.press("Tab");
  await expect.poll(() => page.evaluate(() => Boolean(document.activeElement?.closest(".login-dialog")))).toBe(true);
  await page.keyboard.press("Escape");
  await expect(dialog).toBeHidden();
  await expect(loginButton).toBeFocused();
});

test("减少动画偏好下发布编辑器设置滚动使用 auto", async ({ page }) => {
  await page.route("**/api/v1/auth/me", (route) =>
    route.fulfill({
      json: {
        data: {
          id: "user-100",
          phone: "13800000001",
          nickname: "潮声档案员",
          avatarUrl: null,
          bio: "记录鸣潮实战",
          role: "USER",
        },
      },
    }),
  );
  await page.addInitScript(() => {
    const original = Element.prototype.scrollIntoView;
    Element.prototype.scrollIntoView = function (options) {
      const values = (window as typeof window & { scrollBehaviors?: unknown[] }).scrollBehaviors ?? [];
      values.push(typeof options === "object" && options ? (options as ScrollIntoViewOptions).behavior : undefined);
      (window as typeof window & { scrollBehaviors?: unknown[] }).scrollBehaviors = values;
      original.call(this, options);
    };
  });
  await page.emulateMedia({ reducedMotion: "reduce" });
  await page.setViewportSize({ width: 1440, height: 1000 });
  await page.goto("/publish");
  await page.getByRole("button", { name: "帖子设置" }).click();
  await expect.poll(() => page.evaluate(() => (window as typeof window & { scrollBehaviors?: unknown[] }).scrollBehaviors?.at(-1))).toBe("auto");
});

test("减少动画偏好下帖子互动滚动使用 auto", async ({ page }) => {
  await mockPostDetail(page);
  await page.addInitScript(() => {
    const original = Element.prototype.scrollIntoView;
    Element.prototype.scrollIntoView = function (options) {
      const values = (window as typeof window & { scrollBehaviors?: unknown[] }).scrollBehaviors ?? [];
      values.push(typeof options === "object" && options ? (options as ScrollIntoViewOptions).behavior : undefined);
      (window as typeof window & { scrollBehaviors?: unknown[] }).scrollBehaviors = values;
      original.call(this, options);
    };
  });
  await page.emulateMedia({ reducedMotion: "reduce" });
  await page.setViewportSize({ width: 1440, height: 1000 });
  await page.goto("/guides/10000000-0000-0000-0000-000000000001");

  await page.getByRole("button", { name: /查看 .* 条评论/ }).click();
  await expect.poll(() => page.evaluate(() => (window as typeof window & { scrollBehaviors?: unknown[] }).scrollBehaviors?.at(-1))).toBe("auto");
});

test("桌面端已登录账户区：点头像展开账户面板，含个人中心与退出", async ({ page }) => {
  await page.route("**/api/v1/auth/me", (route) =>
    route.fulfill({
      json: {
        data: {
          id: "user-100",
          phone: "13800000001",
          nickname: "潮声档案员",
          avatarUrl: null,
          bio: "记录鸣潮实战",
          role: "USER",
        },
      },
    }),
  );
  await page.setViewportSize({ width: 1440, height: 1000 });
  await page.goto("/");
  const avatarButton = page.getByRole("button", { name: "打开账户菜单" });
  await expect(avatarButton).toBeVisible();
  await avatarButton.hover();
  const menu = page.getByRole("menu", { name: "账户面板" });
  const profileItem = menu.getByRole("menuitem", { name: "个人中心" });
  const logoutItem = menu.getByRole("menuitem", { name: "退出登录" });
  await expect(profileItem).toBeVisible();
  await expect(profileItem).toHaveAttribute("href", "/profile");
  await expect(logoutItem).toBeVisible();
  await page.keyboard.press("Escape");
  await expect(menu).not.toBeVisible();
});

test("评论编辑器提供表情、图片和提及工具", async ({ page }) => {
  await mockPostDetail(page);
  await page.setViewportSize({ width: 1440, height: 1000 });
  await page.goto("/guides/10000000-0000-0000-0000-000000000001");
  const composer = page.getByRole("region", { name: "评论区" });
  const textarea = composer.getByRole("textbox", { name: "评论内容" });
  await expect(composer.getByRole("button", { name: "插入表情" })).toBeVisible();
  await expect(composer.getByRole("button", { name: "添加图片" })).toBeVisible();
  await expect(composer.getByRole("button", { name: "提及用户" })).toBeVisible();
  await textarea.focus();
  await page.keyboard.press("Tab");
  await expect(composer.getByRole("button", { name: "插入表情" })).toBeFocused();
  await page.keyboard.press("Tab");
  await expect(composer.getByRole("button", { name: "添加图片" })).toBeFocused();
  await page.keyboard.press("Tab");
  await expect(composer.getByRole("button", { name: "提及用户" })).toBeFocused();
  await textarea.fill("准备出发 ");
  await composer.getByRole("button", { name: "插入表情" }).click();
  const emojiPicker = floatingEmojiPicker(page);
  await expect(emojiPicker).toBeVisible();
  await expect(composer.getByRole("menu", { name: "常用表情" })).toHaveCount(0);
  await expect(emojiPicker.getByRole("menuitem", { name: "插入🙂" })).toBeVisible();
  await expect(emojiPicker.getByRole("menuitem", { name: "插入🙂" })).toBeFocused();
  await page.keyboard.press("Enter");
  await expect(emojiPicker).toBeHidden();
  await expect(textarea).toHaveValue(/准备出发/);
  await composer.getByRole("button", { name: "插入表情" }).click();
  await page.keyboard.press("Escape");
  await expect(emojiPicker).toBeHidden();
  await expect(composer.getByRole("button", { name: "插入表情" })).toBeFocused();
  await composer.getByRole("button", { name: "插入表情" }).click();
  await textarea.click();
  await expect(emojiPicker).toBeHidden();
  await composer.getByRole("button", { name: "提及用户" }).click();
  await expect(textarea).toHaveValue(/准备出发 .*@$/);
  const chooserPromise = page.waitForEvent("filechooser");
  await composer.getByRole("button", { name: "添加图片" }).click();
  const chooser = await chooserPromise;
  await chooser.setFiles({ name: "echo.png", mimeType: "image/png", buffer: Buffer.from("demo") });
  await expect(page.locator(".community-toast")).toContainText("评论暂不支持图片附件");
});

test("最窄桌面宽度下表情浮层脱离帖子裁剪且可以插入", async ({ page }) => {
  await mockPostDetail(page);
  await page.setViewportSize(narrowDesktopViewport);
  await page.goto("/guides/10000000-0000-0000-0000-000000000001");
  const composer = page.getByRole("region", { name: "评论区" });
  const textarea = composer.getByRole("textbox", { name: "评论内容" });
  await textarea.scrollIntoViewIfNeeded();
  await textarea.fill("窄屏测试 ");
  await composer.getByRole("button", { name: "插入表情" }).click();

  const emojiPicker = floatingEmojiPicker(page);
  await expect(emojiPicker).toBeVisible();
  await expect(emojiPicker).toHaveCSS("position", "fixed");
  await expect(composer.getByRole("menu", { name: "常用表情" })).toHaveCount(0);
  const trigger = composer.getByRole("button", { name: "插入表情" });
  await page.evaluate(() => window.scrollBy(0, -120));
  await expect
    .poll(async () => {
      const anchorBox = await trigger.boundingBox();
      const pickerBox = await emojiPicker.boundingBox();
      if (!anchorBox || !pickerBox) return false;
      const pickerBottom = pickerBox.y + pickerBox.height;
      const anchorBottom = anchorBox.y + anchorBox.height;
      return Math.abs(pickerBottom - anchorBox.y + 8) < 2 || Math.abs(pickerBox.y - anchorBottom - 8) < 2;
    })
    .toBe(true);
  const pickerBox = await emojiPicker.boundingBox();
  if (!pickerBox) throw new Error("表情浮层没有可测量的边界");
  expect(pickerBox.x).toBeGreaterThanOrEqual(0);
  expect(pickerBox.x + pickerBox.width).toBeLessThanOrEqual(narrowDesktopViewport.width);
  expect(pickerBox.y).toBeGreaterThanOrEqual(0);
  expect(pickerBox.y + pickerBox.height).toBeLessThanOrEqual(narrowDesktopViewport.height);
  await emojiPicker.getByRole("menuitem", { name: "插入🙂" }).click();
  await expect(textarea).toHaveValue(/窄屏测试 .*🙂/);
});
