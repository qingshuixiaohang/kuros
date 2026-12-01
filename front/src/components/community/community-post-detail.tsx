"use client";

import Link from "next/link";
import {
  autoUpdate,
  flip,
  FloatingFocusManager,
  FloatingPortal,
  offset,
  shift,
  useClick,
  useDismiss,
  useFloating,
  useInteractions,
  useRole,
} from "@floating-ui/react";
import { AtSign, ArrowLeft, Bookmark, Clock3, Eye, Flag, Heart, ImagePlus, MessageCircle, Share2, Smile, ThumbsUp } from "lucide-react";
import { useEffect, useMemo, useRef, useState, type FormEvent } from "react";
import { CommunityPageFrame } from "@/components/community/community-pages";
import { CommunityImageCarousel } from "@/components/community/community-carousel";
import { CommunityFollowButton } from "@/components/community/community-follow-button";
import { CommunityAvatar } from "@/components/community/community-avatar";
import { useCommentsQuery, useCreateCommentMutation, useDeleteCommentMutation, usePostInteractionsQuery } from "@/lib/community-queries";
import { useSharedFavorite, useSharedLike } from "@/components/community/like-operations-provider";
import { CommunityReportDialog } from "@/components/community/community-report-dialog";
import { useCommunityDemo } from "@/components/community/community-interactions";
import { ApiError, fetchPost, type ApiComment, type PostInteraction, type ReportTargetType } from "@/lib/api";
import { guides } from "@/lib/mock";
import { DEMO_COVER_BY_SLUG, DEMO_POST_ID_BY_SLUG, extractMarkdownImages, formatPublishedAt, parsePostCount } from "@/lib/post-view";
import { parseMarkdownHeading, renderMarkdown, sectionIdForTitle } from "./markdown";
import type { Guide } from "@/types/community";

type CommentItem = {
  id: string;
  parentId: string | null;
  authorId?: string;
  author: string;
  avatarUrl?: string | null;
  mark: string;
  tone: Guide["avatarTone"];
  date: string;
  floor: string;
  content: string;
  likes: number;
  deleted?: boolean;
  authorComment?: boolean;
  pinned?: boolean;
};

type ArticleSection = {
  id: string;
  title: string;
};

const commentEmojis = ["🙂", "👍", "✨", "😭", "🎉", "❤️"];

function commentFromApi(comment: ApiComment, authorName: string, index: number): CommentItem {
  return {
    id: comment.id,
    parentId: comment.parentId,
    authorId: comment.author.id,
    author: comment.author.nickname,
    avatarUrl: comment.author.avatarUrl,
    mark: comment.author.nickname.slice(0, 1),
    tone: comment.author.id === "10000000-0000-0000-0000-000000000001" ? "blue" : "dark",
    date: comment.createdAt.slice(5, 16).replace("T", " "),
    floor: comment.parentId ? "回复" : index + 1 + "楼",
    content: comment.content,
    likes: comment.likeCount,
    deleted: comment.deleted,
    authorComment: comment.author.nickname === authorName,
  };
}

function formatCount(value: number) {
  if (value >= 10000) return (value / 10000).toFixed(value >= 100000 ? 0 : 1).replace(/\.0$/, "") + "w";
  return String(value);
}

function getArticleSections(content?: string): ArticleSection[] {
  const contentHeadings =
    content
      ?.split("\n")
      .map(parseMarkdownHeading)
      .filter((title): title is string => Boolean(title)) ?? [];
  const titles = content === undefined ? ["一、先确定队伍节奏", "二、角色与声骸选择", "三、实战检查清单"] : contentHeadings;
  return titles.map((title, index) => ({ id: sectionIdForTitle(title, index), title }));
}

function scrollToElement(element: HTMLElement | null) {
  if (!element) return;
  element.scrollIntoView({ behavior: window.matchMedia("(prefers-reduced-motion: reduce)").matches ? "auto" : "smooth", block: "start" });
}

function PostReactionRail({ guide, postId }: { guide: Guide; postId: string }) {
  const { requestLogin, notify, user } = useCommunityDemo();
  const interactionsQuery = usePostInteractionsQuery(postId, user?.id);
  const interactionUnavailable = interactionsQuery.isError;
  const interaction: PostInteraction = interactionsQuery.data ?? {
    postId,
    likeCount: guide.likeCount ?? parsePostCount(guide.likes),
    favoriteCount: 0,
    liked: false,
    favorited: false,
  };
  const like = useSharedLike(postId, interaction);
  const favorite = useSharedFavorite(postId, { favorited: interaction.favorited, favoriteCount: interaction.favoriteCount });
  const display = { ...interaction, liked: like.liked, likeCount: like.likeCount, favorited: favorite.favorited, favoriteCount: favorite.favoriteCount };
  async function change(kind: "like" | "favorite") {
    try {
      if (kind === "like") {
        if (!user) {
          notify("登录后请再次点赞");
          return;
        }
        if (!like.start()) notify("点赞暂不可用，请稍后重试");
      } else {
        if (!user) {
          notify("登录后请再次收藏");
          return;
        }
        if (!favorite.start()) notify("收藏暂不可用，请稍后重试");
      }
    } catch (error) {
      notify(error instanceof Error ? error.message : "操作失败，请稍后重试");
    }
  }
  function protect(action: () => void) {
    requestLogin(action);
  }
  return (
    <aside className="post-reaction-rail" aria-label="帖子互动">
      <button type="button" onClick={() => scrollToElement(document.getElementById("comments"))} aria-label={"查看 " + guide.replies + " 条评论"}>
        <MessageCircle size={26} />
        <span>{guide.replies}</span>
      </button>
      {interactionUnavailable && !like.pending && !favorite.pending ? (
        <div className="post-reaction-error" role="status">
          <span>互动状态暂不可用，请重试。</span>
          <button className="secondary-button" onClick={() => interactionsQuery.refetch()} type="button">
            重新加载互动状态
          </button>
        </div>
      ) : (
        <>
          <button
            className={display.liked ? "is-active" : ""}
            disabled={like.pending}
            type="button"
            onClick={() =>
              protect(() => {
                void change("like");
              })
            }
            aria-label={display.liked ? "取消点赞" : "点赞"}
          >
            <Heart fill={display.liked ? "currentColor" : "none"} size={27} />
            <span>{display.likeCount}</span>
          </button>
          {like.pending && <span role="status">点赞待确认</span>}
          <button
            className={display.favorited ? "is-active is-bookmarked" : ""}
            disabled={favorite.pending}
            type="button"
            onClick={() =>
              protect(() => {
                void change("favorite");
              })
            }
            aria-label={display.favorited ? "取消收藏" : "收藏"}
          >
            <Bookmark fill={display.favorited ? "currentColor" : "none"} size={27} />
            <span>{display.favorited ? "已藏" : "收藏"}</span>
          </button>
          {favorite.pending && <span role="status">收藏待确认</span>}
        </>
      )}
    </aside>
  );
}

function PostAuthorCard({ guide, authorId, sections }: { guide: Guide; authorId?: string; sections: ArticleSection[] }) {
  return (
    <aside aria-label="帖子上下文" className="post-context-rail">
      <section className="post-author-card">
        <div className="post-author-card-top">
          <CommunityAvatar avatarUrl={guide.avatarUrl} className={"author-avatar author-avatar--" + guide.avatarTone} identity={guide.author} />
          <div>
            <strong>{guide.author}</strong>
            <span>
              <Eye size={13} /> {guide.views} 阅读
            </span>
          </div>
        </div>
        <p>一起来记录鸣潮里的配队、探索和实战心得。</p>
        <CommunityFollowButton fallbackKey={guide.author} targetUserId={authorId} />
      </section>
      {sections.length > 0 && (
        <nav aria-label="帖子目录" className="post-outline">
          <h2>帖子目录</h2>
          <ol>
            {sections.map((section) => (
              <li key={section.id}>
                <a href={`#${section.id}`}>{section.title}</a>
              </li>
            ))}
          </ol>
        </nav>
      )}
      <section className="post-topic-card">
        <h2>分区</h2>
        <Link href={"/search?q=" + encodeURIComponent(guide.category)}>{guide.category}</Link>
        <h2>话题</h2>
        <div>
          {guide.tags.map((tag) => (
            <Link href={"/search?q=" + encodeURIComponent(tag)} key={tag}>
              {tag}
            </Link>
          ))}
        </div>
      </section>
    </aside>
  );
}

function CommentComposer({
  onComment,
  replyTo,
  replyLabel,
  onCancel,
}: {
  onComment: (content: string, parentId: string | null) => Promise<void>;
  replyTo: string | null;
  replyLabel?: string;
  onCancel: () => void;
}) {
  const { loggedIn, notify, requestLogin } = useCommunityDemo();
  const [draft, setDraft] = useState("");
  const [emojiOpen, setEmojiOpen] = useState(false);
  const textareaRef = useRef<HTMLTextAreaElement>(null);
  const imageInputRef = useRef<HTMLInputElement>(null);
  const { context, refs, floatingStyles } = useFloating({
    open: emojiOpen,
    onOpenChange: setEmojiOpen,
    placement: "top-start",
    strategy: "fixed",
    middleware: [offset(8), flip({ padding: 8 }), shift({ padding: 8 })],
    whileElementsMounted: autoUpdate,
  });
  const { setReference, setFloating } = refs;
  const click = useClick(context);
  const dismiss = useDismiss(context, { outsidePressEvent: "pointerdown" });
  const role = useRole(context, { role: "menu" });
  const { getReferenceProps, getFloatingProps } = useInteractions([click, dismiss, role]);
  function insertAtCursor(value: string) {
    const textarea = textareaRef.current;
    const start = textarea?.selectionStart ?? draft.length;
    const end = textarea?.selectionEnd ?? draft.length;
    const next = draft.slice(0, start) + value + draft.slice(end);
    setDraft(next);
    window.requestAnimationFrame(() => {
      textarea?.focus();
      textarea?.setSelectionRange(start + value.length, start + value.length);
    });
  }
  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const content = draft.trim();
    if (!content) return;
    requestLogin(() => {
      void onComment(content, replyTo)
        .then(() => setDraft(""))
        .catch(() => {
          /* The composer keeps the draft after a failed request. */
        });
    });
  }
  return (
    <form className="comment-composer" onSubmit={submit}>
      {replyTo && (
        <div className="comment-replying">
          <span>正在回复 {replyLabel ?? "这条评论"}</span>
          <button type="button" onClick={onCancel}>
            取消回复
          </button>
        </div>
      )}
      <textarea
        aria-label="评论内容"
        ref={textareaRef}
        value={draft}
        onChange={(event) => setDraft(event.target.value)}
        placeholder={loggedIn ? "留下你的看法，和漂泊者聊聊这篇攻略..." : "登录后参与讨论，分享你的实战心得..."}
        maxLength={1000}
      />
      <div className="comment-composer-tools">
        <div className="comment-composer-tool-group">
          <button aria-label="插入表情" className="comment-tool-button" ref={setReference} type="button" {...getReferenceProps()}>
            <Smile size={17} />
          </button>
          <FloatingPortal>
            {emojiOpen && (
              <FloatingFocusManager context={context} modal={false} initialFocus={0} returnFocus>
                <div
                  aria-label="常用表情"
                  className="comment-emoji-picker"
                  data-placement={context.placement}
                  ref={setFloating}
                  style={floatingStyles}
                  {...getFloatingProps()}
                >
                  {commentEmojis.map((emoji) => (
                    <button
                      aria-label={`插入${emoji}`}
                      key={emoji}
                      onClick={() => {
                        insertAtCursor(emoji);
                        setEmojiOpen(false);
                      }}
                      role="menuitem"
                      type="button"
                    >
                      {emoji}
                    </button>
                  ))}
                </div>
              </FloatingFocusManager>
            )}
          </FloatingPortal>
          <button
            aria-label="添加图片"
            className="comment-tool-button"
            onClick={() => imageInputRef.current?.click()}
            title="评论图片附件暂未接入"
            type="button"
          >
            <ImagePlus size={17} />
          </button>
          <input
            accept="image/*"
            aria-hidden="true"
            className="comment-image-input"
            onChange={(event) => {
              if (event.target.files?.length) {
                notify("评论暂不支持图片附件，图片上传将在后续版本接入。");
                event.target.value = "";
              }
            }}
            ref={imageInputRef}
            tabIndex={-1}
            type="file"
          />
          <button aria-label="提及用户" className="comment-tool-button" onClick={() => insertAtCursor("@")} type="button">
            <AtSign size={17} />
          </button>
        </div>
        <span>{draft.length} / 1000</span>
        <button type="submit">评论</button>
      </div>
    </form>
  );
}

function PostComments({
  postId,
  authorName,
  postAuthorId,
  commentCount,
  onReport,
  onCommentsChanged,
}: {
  postId: string;
  authorName: string;
  postAuthorId?: string;
  commentCount: number;
  onReport: (commentId: string) => void;
  onCommentsChanged: () => void;
}) {
  // 排序 state 必须先声明——下面的 useCommentsQuery 依赖它
  const [onlyAuthor, setOnlyAuthor] = useState(false);
  const [sortNewest, setSortNewest] = useState(false);
  const [replyTo, setReplyTo] = useState<string | null>(null);
  const { loggedIn, user, requestLogin, notify } = useCommunityDemo();

  // 评论读走 react-query：发评论后 invalidate 会触发重取，排序和分页
  // 由服务端决定（本地 unshift 在"最热"排序下位置就是错的）
  const commentsQuery = useCommentsQuery({ postId, sort: sortNewest ? "latest" : "hot" });
  const createMutation = useCreateCommentMutation(postId);
  const deleteMutation = useDeleteCommentMutation(postId);
  const comments = useMemo(
    () => (commentsQuery.data?.pages.flatMap((page) => page.items) ?? []).map((comment, index) => commentFromApi(comment, authorName, index)),
    [commentsQuery.data, authorName],
  );
  const canDeleteComments = postAuthorId !== undefined && user?.id === postAuthorId;
  const loading = commentsQuery.isPending;
  // 读失败和写失败共用这一个错误位：原实现里 submitComment 的 catch 会
  // setApiError，迁到 mutation 时只留下了 notify，内联错误行从此不再亮。
  // 这里把 createMutation.isError 也接进来，两种失败都能看到。
  const apiError = commentsQuery.isError
    ? "评论加载失败，请稍后重试。"
    : commentsQuery.isFetchNextPageError
      ? "后续评论加载失败，请重试。"
      : createMutation.isError
        ? "评论发布失败，请稍后重试。"
        : "";

  const visibleComments = useMemo(() => (onlyAuthor ? comments.filter((comment) => comment.authorComment) : comments), [comments, onlyAuthor]);

  async function submitComment(content: string, parentId: string | null) {
    try {
      await createMutation.mutateAsync({ content, parentId });
      setReplyTo(null);
      onCommentsChanged();
      notify(parentId ? "回复已发布" : "评论已发布");
    } catch (error) {
      // 内联错误位要跟着亮：只弹 toast 的话，提示 2.6s 后就消失了，
      // 用户看不到"为什么没发出去"，而评论框里的内容还在，容易重复提交。
      // createMutation.isError 驱动同一个 apiError，读失败也走这里。
      notify(error instanceof Error ? error.message : "评论发布失败，请稍后重试");
    }
  }

  async function removeComment(commentId: string) {
    try {
      await deleteMutation.mutateAsync(commentId);
      onCommentsChanged();
      notify("评论已删除");
    } catch (error) {
      notify(error instanceof Error ? error.message : "删除失败，请稍后重试");
    }
  }

  return (
    <section aria-label="评论区" className="post-comments" id="comments">
      <div className="comments-heading">
        <div>
          <button className={!onlyAuthor ? "is-active" : ""} onClick={() => setOnlyAuthor(false)} type="button">
            全部评论<span>{commentCount}</span>
          </button>
          <button className={onlyAuthor ? "is-active" : ""} onClick={() => setOnlyAuthor(true)} type="button">
            只看楼主
          </button>
        </div>
        <div>
          <button className={!sortNewest ? "is-active" : ""} onClick={() => setSortNewest(false)} type="button">
            默认
          </button>
          <i />{" "}
          <button className={sortNewest ? "is-active" : ""} onClick={() => setSortNewest(true)} type="button">
            最新
          </button>
        </div>
      </div>
      <CommentComposer
        onComment={submitComment}
        onCancel={() => setReplyTo(null)}
        replyLabel={comments.find((comment) => comment.id === replyTo)?.author}
        replyTo={replyTo}
      />
      {apiError && (
        <p className="comment-inline-status" role="status">
          {apiError}
        </p>
      )}
      {loading && <p className="comment-inline-status">正在整理漂泊者的留言…</p>}
      {!loading && !commentsQuery.isError && comments.length === 0 && <p className="comment-inline-status">还没有评论，来抢沙发吧。</p>}
      <div className="comment-list">
        {visibleComments.map((comment) => (
          <article
            className={"comment-item" + (comment.parentId ? " comment-item--reply" : "") + (comment.pinned ? " comment-item--pinned" : "")}
            key={comment.id}
          >
            <CommunityAvatar avatarUrl={comment.avatarUrl} className={"author-avatar author-avatar--" + comment.tone} identity={comment.author} />
            <div className="comment-item-main">
              <div className="comment-item-meta">
                <strong>
                  {comment.author}
                  {comment.authorComment && <em>楼主</em>}
                  {comment.pinned && <em className="pinned-badge">置顶</em>}
                </strong>
                <span>
                  {comment.floor} · {comment.date}
                </span>
              </div>
              <p className={comment.deleted ? "comment-deleted" : ""}>{comment.content}</p>
              <div className="comment-item-actions">
                <span className="comment-like-count">
                  <ThumbsUp size={14} />
                  {comment.likes}
                </span>
                {!comment.deleted && !comment.parentId && (
                  <button
                    type="button"
                    onClick={() => {
                      if (loggedIn) setReplyTo(comment.id);
                      else requestLogin(() => setReplyTo(comment.id));
                    }}
                  >
                    回复
                  </button>
                )}
                <button type="button" onClick={() => onReport(comment.id)}>
                  举报
                </button>
                {canDeleteComments && !comment.deleted && (
                  <button type="button" onClick={() => void removeComment(comment.id)}>
                    删除
                  </button>
                )}
              </div>
            </div>
          </article>
        ))}
      </div>
      {commentsQuery.hasNextPage && !commentsQuery.isError && (
        <div className="comment-pagination">
          <button disabled={commentsQuery.isFetchingNextPage} onClick={() => void commentsQuery.fetchNextPage()} type="button">
            {commentsQuery.isFetchingNextPage ? "正在加载…" : "加载更多评论"}
          </button>
        </div>
      )}
    </section>
  );
}

function GuideArticle({ content }: { content?: string }) {
  if (content) return <div className="post-detail-body">{renderMarkdown(content)}</div>;
  return (
    <div className="post-detail-body">
      <p>这篇攻略记录了当前版本下的实战测试结果，适合已经完成主线并准备进一步提升队伍强度的漂泊者。</p>
      <h2 id="section-team-rhythm">一、先确定队伍节奏</h2>
      <p>先用主输出完成关键技能循环，再让协同角色补充增益和伤害。不要为了追求面板而牺牲实际的轮切顺序，稳定完成一轮循环通常比单次数字更重要。</p>
      <div className="article-note">
        <Clock3 size={17} />
        <span>核心思路：把共鸣效率、技能冷却和声骸触发安排在同一条循环线上。</span>
      </div>
      <h2 id="section-character-echoes">二、角色与声骸选择</h2>
      <p>优先选择能覆盖队伍空窗期的协同角色。声骸方面，先满足套装效果，再根据主词条和副词条逐步替换。</p>
      <div className="article-table">
        <div>
          <span>位置</span>
          <strong>推荐方向</strong>
        </div>
        <div>
          <span>主输出</span>
          <strong>优先保证共鸣技能循环</strong>
        </div>
        <div>
          <span>协同位</span>
          <strong>补充增益并缩短空窗期</strong>
        </div>
        <div>
          <span>声骸</span>
          <strong>套装效果优先于单件面板</strong>
        </div>
      </div>
      <h2 id="section-checklist">三、实战检查清单</h2>
      <ul>
        <li>进入战斗前确认声骸和武器资源是否已经分配。</li>
        <li>先练习一轮完整循环，再根据实战表现调整顺序。</li>
        <li>深塔环境变化时，优先替换功能位，而不是盲目更换主输出。</li>
      </ul>
    </div>
  );
}

export function GuidePostDetailPage({ slug }: { slug: string }) {
  // 演示 slug（changli-team 等）：本地 demo 文章本身就是该 slug 的内容，后端可用时被真实数据替换、
  // 不可用时降级展示并明确标注；UUID slug：只认后端数据——404 显示"不存在或已删除"，
  // 网络错误显示重试，绝不渲染其他文章冒充（架构巡检 #2/#12）
  const demoGuide = guides.find((item) => item.id === slug);
  const apiPostId = DEMO_POST_ID_BY_SLUG[slug] ?? slug;
  const [guide, setGuide] = useState<Guide | null>(demoGuide ?? null);
  const [usingDemo, setUsingDemo] = useState(demoGuide != null);
  const [authorId, setAuthorId] = useState<string>();
  // 演示 slug 初始即可渲染 demo 内容（后端可用后被真实数据替换）；UUID slug 从 loading 开始
  const [status, setStatus] = useState<"loading" | "ready" | "notFound" | "error">(() => (demoGuide ? "ready" : "loading"));
  const [reloadKey, setReloadKey] = useState(0);
  const loadedPostId = useRef<string | null>(null);
  const [reportTarget, setReportTarget] = useState<{ type: ReportTargetType; id: string } | null>(null);
  const { notify, requestLogin } = useCommunityDemo();
  const sections = useMemo(() => (guide ? getArticleSections(guide.content) : []), [guide]);
  async function sharePost() {
    try {
      if (!navigator.clipboard) throw new Error("clipboard unavailable");
      await navigator.clipboard.writeText(new URL(`/guides/${apiPostId}`, window.location.origin).href);
      notify("链接已复制，可以分享给你的队友。");
    } catch {
      notify("复制失败，请手动复制当前页面地址。");
    }
  }
  useEffect(() => {
    let cancelled = false;
    fetchPost(apiPostId)
      .then((post) => {
        if (cancelled) return;
        const apiMediaUrls = post.media?.length
          ? post.media
              .slice()
              .sort((left, right) => left.sortOrder - right.sortOrder)
              .map((item) => item.url)
          : undefined;
        setGuide({
          id: post.id,
          category: post.category,
          title: post.title,
          excerpt: post.excerpt,
          content: post.content,
          coverImageUrl: post.coverImageUrl,
          mediaUrls:
            apiMediaUrls ?? (post.mediaUrls?.length ? post.mediaUrls : post.coverImageUrl ? [post.coverImageUrl] : extractMarkdownImages(post.content)),
          author: post.author.nickname,
          avatarUrl: post.author.avatarUrl,
          authorMark: post.author.nickname.slice(0, 1),
          avatarTone: "dark",
          publishedAt: post.publishedAt,
          views: formatCount(post.viewCount),
          replies: post.commentCount,
          likes: formatCount(post.likeCount),
          tags: post.tags,
        });
        loadedPostId.current = apiPostId;
        setAuthorId(post.author.id);
        setUsingDemo(false);
        setStatus("ready");
      })
      .catch((error) => {
        if (cancelled) return;
        if (error instanceof ApiError && error.status === 404) {
          loadedPostId.current = null;
          setStatus("notFound");
          return;
        }
        if (loadedPostId.current === apiPostId) {
          notify("评论数暂未更新，请稍后刷新页面。");
          return;
        }
        if (demoGuide) {
          setUsingDemo(true);
          setStatus("ready");
          return;
        }
        setStatus("error");
      });
    return () => {
      cancelled = true;
    };
  }, [apiPostId, demoGuide, notify, reloadKey, slug]);

  if (status === "notFound")
    return (
      <CommunityPageFrame activeNav="guides" hideRail hideSidebar>
        <article className="post-detail-page">
          <Link className="back-link" href="/guides">
            <ArrowLeft size={15} />
            返回攻略列表
          </Link>
          <div className="empty-state">
            <p>帖子不存在或已删除。</p>
            <Link className="secondary-button" href="/guides">
              回到攻略列表逛逛
            </Link>
          </div>
        </article>
      </CommunityPageFrame>
    );
  if (status === "error" || !guide) {
    const pending = status === "loading";
    return (
      <CommunityPageFrame activeNav="guides" hideRail hideSidebar>
        <article className="post-detail-page">
          <Link className="back-link" href="/guides">
            <ArrowLeft size={15} />
            返回攻略列表
          </Link>
          <div className="empty-state">
            {pending ? (
              <p>正在加载帖子…</p>
            ) : (
              <>
                <p>帖子暂时无法加载，请检查后端服务。</p>
                <button className="secondary-button" onClick={() => setReloadKey((key) => key + 1)} type="button">
                  重新加载
                </button>
              </>
            )}
          </div>
        </article>
      </CommunityPageFrame>
    );
  }
  return (
    <CommunityPageFrame activeNav="guides" hideRail hideSidebar>
      <div className="post-detail-layout">
        <PostReactionRail guide={guide} postId={apiPostId} />
        <article className="post-detail-page">
          <Link className="back-link" href="/guides">
            <ArrowLeft size={15} />
            返回攻略列表
          </Link>
          <header className="post-detail-heading">
            <div className="post-detail-kicker">
              <span className="guide-type">{guide.category}</span>
              <span>原创</span>
              <time>{formatPublishedAt(guide.publishedAt)}</time>
            </div>
            <h1>{guide.title}</h1>
            <p>{guide.excerpt}</p>
            <div className="detail-author">
              <CommunityAvatar avatarUrl={guide.avatarUrl} className={"author-avatar author-avatar--" + guide.avatarTone} identity={guide.author} />
              <div>
                <strong>{guide.author}</strong>
                <small>攻略作者 · {guide.views} 阅读</small>
              </div>
              <CommunityFollowButton className="follow-button" fallbackKey={guide.author} targetUserId={authorId} />
            </div>
          </header>
          <CommunityImageCarousel
            className="post-cover"
            images={(guide.mediaUrls?.length
              ? guide.mediaUrls
              : [guide.coverImageUrl ?? DEMO_COVER_BY_SLUG[guide.id] ?? DEMO_COVER_BY_SLUG[slug] ?? "/art/guide-sword.webp"]
            ).map((src) => ({ alt: guide.title + "配图", src }))}
            label={`${guide.title}帖子配图轮播`}
            priority
          />
          <GuideArticle content={guide.content} />
          <div className="post-detail-footer">
            <span>阅读 {guide.views}</span>
            <button type="button" onClick={() => requestLogin(() => setReportTarget({ type: "POST", id: apiPostId }))}>
              <Flag size={14} />
              举报
            </button>
            <button type="button" onClick={() => void sharePost()}>
              <Share2 size={14} />
              分享
            </button>
          </div>
          <PostComments
            authorName={guide.author}
            postAuthorId={authorId}
            commentCount={guide.replies}
            onCommentsChanged={() => setReloadKey((key) => key + 1)}
            onReport={(commentId) => requestLogin(() => setReportTarget({ type: "COMMENT", id: commentId }))}
            postId={apiPostId}
          />
          {usingDemo && <p className="api-fallback-note">{status === "loading" ? "正在从后端加载最新内容…" : "后端暂不可用，当前显示本地 Demo 数据。"}</p>}
        </article>
        <PostAuthorCard authorId={authorId} guide={guide} sections={sections} />
        {reportTarget && (
          <CommunityReportDialog
            onClose={() => setReportTarget(null)}
            onSuccess={() => setReportTarget(null)}
            targetId={reportTarget.id}
            targetType={reportTarget.type}
          />
        )}
      </div>
    </CommunityPageFrame>
  );
}
