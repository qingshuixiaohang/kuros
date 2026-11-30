package com.kuros.kurosbackend.post.service;

import com.kuros.kurosbackend.post.api.CreatePostRequest;
import com.kuros.kurosbackend.post.api.PostDetailResponse;
import com.kuros.kurosbackend.media.domain.MediaAsset;
import com.kuros.kurosbackend.media.domain.MediaAssetStatus;
import com.kuros.kurosbackend.media.storage.StorageStrategy;
import com.kuros.kurosbackend.post.domain.PostMedia;
import com.kuros.kurosbackend.post.domain.CommunityPost;
import com.kuros.kurosbackend.post.domain.ContentTag;
import com.kuros.kurosbackend.post.domain.PostType;
import com.kuros.kurosbackend.post.domain.PostStatus;
import com.kuros.kurosbackend.shared.exception.AuthRequestException;
import com.kuros.kurosbackend.shared.exception.ForbiddenException;
import com.kuros.kurosbackend.shared.exception.ResourceNotFoundException;
import com.kuros.kurosbackend.feed.event.PostPublishedEvent;
import com.kuros.kurosbackend.post.repository.CommunityPostRepository;
import com.kuros.kurosbackend.post.repository.ContentTagRepository;
import com.kuros.kurosbackend.media.repository.MediaAssetRepository;
import com.kuros.kurosbackend.post.repository.PostMediaRepository;
import com.kuros.kurosbackend.shared.cache.CacheInvalidationAfterCommit;
import com.kuros.kurosbackend.shared.cache.CacheNames;
import com.kuros.kurosbackend.shared.cache.TwoLevelCache;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class PostPublishingService {

    private final CommunityPostRepository postRepository;
    private final ContentTagRepository tagRepository;
    private final CommunityPostService postService;
    private final MediaAssetRepository mediaAssetRepository;
    private final PostMediaRepository postMediaRepository;
    private final TwoLevelCache twoLevelCache;
    private final Counter postsPublishedCounter;
    private final Timer postsPublishTimer;
    private final ApplicationEventPublisher eventPublisher;
    private final StorageStrategy storageStrategy;

    public PostPublishingService(
            CommunityPostRepository postRepository,
            ContentTagRepository tagRepository,
            CommunityPostService postService,
            MediaAssetRepository mediaAssetRepository,
            PostMediaRepository postMediaRepository,
            TwoLevelCache twoLevelCache,
            Counter postsPublishedCounter,
            Timer postsPublishTimer,
            ApplicationEventPublisher eventPublisher,
            StorageStrategy storageStrategy
    ) {
        this.postRepository = postRepository;
        this.tagRepository = tagRepository;
        this.postService = postService;
        this.mediaAssetRepository = mediaAssetRepository;
        this.postMediaRepository = postMediaRepository;
        this.twoLevelCache = twoLevelCache;
        this.postsPublishedCounter = postsPublishedCounter;
        this.postsPublishTimer = postsPublishTimer;
        this.eventPublisher = eventPublisher;
        this.storageStrategy = storageStrategy;
    }

    @Transactional
    public PostDetailResponse publish(CreatePostRequest request, String authorId) {
        return postsPublishTimer.record(() -> {
            // split-07：不再校验作者在本库存在（用户表已迁出）——
            // 能通过会话鉴权即为 kuros-user 认定的登录用户，无需本库二次确认
            ValidatedPost input = validate(request);
            List<String> tagNames = normalizeTags(request.tags());
            CommunityPost post = CommunityPost.publish(authorId, input.type(), input.category(), input.title(), input.excerpt(), input.content(), LocalDateTime.now());
            post.addTags(tagNames.stream().map(name -> tagRepository.findByName(name).orElseGet(() -> tagRepository.save(new ContentTag(name)))).toList());
            CommunityPost saved = postRepository.save(post);
            replaceMedia(saved.getId(), List.of(), mediaAssets(request.mediaAssetIds(), input.content(), authorId, null));
            // 业务指标埋点：每发布一个帖子计数器 +1
            postsPublishedCounter.increment();
            // 切片 #12：发帖成功后 emit PostPublishedEvent，由 FeedFanoutListener
            // @TransactionalEventListener(AFTER_COMMIT) 在事务提交后扇出到粉丝 timeline。
            // 不直接调用 FeedTimelineStore 是因为：① 解耦 post 与 feed 模块；② 时序保证
            // （AFTER_COMMIT 确保帖子已落库，粉丝读 timeline 时 DB 可查）。
            eventPublisher.publishEvent(new PostPublishedEvent(saved.getId(), authorId, saved.getPublishedAt()));
            // 版本栅栏（Issue #205）：新建帖尚无版本键，若不建立版本基线，后续读会因版本键缺失
            // 被判为异常而永不回填。提交后失效一次，建立版本键基线（INCR 版本 + DEL 尚不存在的内容键）。
            CacheInvalidationAfterCommit.run(() -> twoLevelCache.evict(CacheNames.POST_DETAIL, saved.getId()));
            return postService.findPublishedByIdForWrite(saved.getId());
        });
    }

    // 切片 #13：内容变更 → 显式驱逐两级缓存（L1+L2），替代原 @CacheEvict（注解只清 L1 Caffeine，清不掉 L2 Redis）。
    // 驱逐与回填时机（审计 H1）：必须延迟到事务提交后。Redis 是非事务资源，若在事务内
    // evict + 让下面的 findPublishedById 回填，一旦 replaceMedia 之后 flush 失败导致回滚，
    // L2 里残留的是从未提交的新内容、旧内容又已被清掉，只能等 TTL 过期——幽灵数据。
    // 提交后再失效还顺带避免一次无谓的跨节点广播（回滚时 evict 成本纯属白花）。
    // 返回值在事务内绕过缓存组装，读取本次修改且不将未提交内容写入缓存。
    @Transactional
    public PostDetailResponse update(String postId, String authorId, CreatePostRequest request) {
        CommunityPost post = ownedPost(postId, authorId);
        ValidatedPost input = validate(request);
        List<String> tagNames = normalizeTags(request.tags());
        post.update(input.type(), input.category(), input.title(), input.excerpt(), input.content(), LocalDateTime.now());
        post.replaceTags(tagNames.stream().map(name -> tagRepository.findByName(name).orElseGet(() -> tagRepository.save(new ContentTag(name)))).toList());
        postRepository.save(post);
        replaceMedia(post.getId(), postMediaRepository.findAllByPostId(post.getId()), mediaAssets(request.mediaAssetIds(), input.content(), authorId, post.getId()));
        CacheInvalidationAfterCommit.run(() -> twoLevelCache.evict(CacheNames.POST_DETAIL, postId));
        return postService.findPublishedByIdForWrite(post.getId());
    }

    @Transactional
    public void delete(String postId, String authorId) {
        CommunityPost post = postRepository.findById(postId)
                .orElseThrow(() -> new ResourceNotFoundException("POST_NOT_FOUND", "帖子不存在或已删除"));
        if (!authorId.equals(post.getAuthorId())) {
            throw new ForbiddenException("只能管理自己的帖子");
        }
        // 内容删除 → 驱逐两级缓存（L1+L2），替代原 @CacheEvict（注解清不掉 L2 Redis）。
        // 延迟到提交后（审计 H1）：回滚时帖子并未删除，缓存却已被清，读路径 miss 后
        // 回源 DB 得到旧数据再回填——功能上能自愈，但白花一次跨节点失效广播。
        CacheInvalidationAfterCommit.run(() -> twoLevelCache.evict(CacheNames.POST_DETAIL, postId));
        if (post.getStatus() != PostStatus.DELETED) {
            post.delete(LocalDateTime.now());
        }
    }

    @Transactional(readOnly = true)
    public void ensurePublished(String postId) {
        postRepository.findByIdAndStatus(postId, PostStatus.PUBLISHED)
                .orElseThrow(() -> new ResourceNotFoundException("POST_NOT_FOUND", "帖子不存在或已删除"));
    }

    @Transactional
    public void deleteForModeration(String postId) {
        postRepository.findById(postId).ifPresent(post -> {
            if (post.getStatus() == PostStatus.PUBLISHED) {
                post.delete(LocalDateTime.now());
            }
        });
        CacheInvalidationAfterCommit.run(() -> twoLevelCache.evict(CacheNames.POST_DETAIL, postId));
    }

    @Transactional(readOnly = true)
    public Map<String, ReportTargetContext> findReportTargetContexts(Collection<String> postIds) {
        if (postIds == null || postIds.isEmpty()) return Map.of();
        List<String> normalizedIds = postIds.stream().filter(Objects::nonNull).distinct().toList();
        return postRepository.findAllById(normalizedIds).stream()
                .collect(Collectors.toMap(
                        CommunityPost::getId,
                        post -> new ReportTargetContext(post.getId(), post.getTitle(), post.getExcerpt())
                ));
    }

    public record ReportTargetContext(String postId, String title, String excerpt) {
    }

    private CommunityPost ownedPost(String postId, String authorId) {
        CommunityPost post = postRepository.findById(postId)
                .orElseThrow(() -> new ResourceNotFoundException("POST_NOT_FOUND", "帖子不存在或已删除"));
        if (!authorId.equals(post.getAuthorId())) {
            throw new ForbiddenException("只能管理自己的帖子");
        }
        if (post.getStatus() == PostStatus.DELETED) {
            throw new ResourceNotFoundException("POST_NOT_FOUND", "帖子不存在或已删除");
        }
        return post;
    }

    private ValidatedPost validate(CreatePostRequest request) {
        if (request == null) throw new AuthRequestException("POST_INVALID", "帖子内容不能为空");
        PostType type = parseType(request.type());
        String category = required(request.category(), "POST_CATEGORY_REQUIRED", "请选择内容分类", 64);
        String title = required(request.title(), "POST_TITLE_REQUIRED", "请输入帖子标题", 200);
        String content = required(request.content(), "POST_CONTENT_REQUIRED", "请输入帖子正文", 50000);
        String excerpt = request.excerpt() == null || request.excerpt().isBlank() ? summarize(content) : required(request.excerpt(), "POST_EXCERPT_INVALID", "帖子摘要不能为空", 500);
        return new ValidatedPost(type, category, title, excerpt, content);
    }

    private record ValidatedPost(PostType type, String category, String title, String excerpt, String content) {}

    private PostType parseType(String value) {
        try { return PostType.valueOf(value == null ? "" : value.trim().toUpperCase()); }
        catch (IllegalArgumentException exception) { throw new AuthRequestException("POST_TYPE_INVALID", "内容类型不合法"); }
    }

    private String required(String value, String code, String message, int maxLength) {
        if (value == null || value.isBlank()) throw new AuthRequestException(code, message);
        String normalized = value.trim();
        if (normalized.length() > maxLength) throw new AuthRequestException(code, message + "，长度不能超过 " + maxLength + " 个字符");
        return normalized;
    }

    private String summarize(String content) {
        // 摘要兜底前先剥 Markdown 结构语法（真实踩坑：图片帖摘要原样展示 "!![O7.jpg](http://...)"，
        // 且 URL 里的连字符被当列表符号打成空格）：图片语法整段剔除（裸 URL 不是可读摘要）、
        // 链接语法保留链接文字；剥完为空（纯图片帖）则回退用首图 alt 兜底，避免摘要空白。
        Matcher image = Pattern.compile("!\\[([^\\]]*)\\]\\([^)]*\\)").matcher(content);
        String firstImageAlt = image.find() ? image.group(1).trim() : "";
        String plain = content
                .replaceAll("!\\[[^\\]]*\\]\\([^)]*\\)", " ")
                .replaceAll("\\[([^\\]]*)\\]\\([^)]*\\)", "$1")
                .replaceAll("[#>*_`~-]", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (plain.isEmpty() && !firstImageAlt.isEmpty()) plain = firstImageAlt;
        return plain.length() <= 500 ? plain : plain.substring(0, 500);
    }

    private List<String> normalizeTags(List<String> tags) {
        if (tags == null) return List.of();
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        for (String tag : tags) {
            if (tag == null || tag.isBlank()) continue;
            String value = tag.trim();
            if (value.length() > 64) throw new AuthRequestException("POST_TAG_INVALID", "标签长度不能超过 64 个字符");
            normalized.add(value);
        }
        if (normalized.size() > 10) throw new AuthRequestException("POST_TAG_INVALID", "最多添加 10 个标签");
        return List.copyOf(normalized);
    }

    private ValidatedMedia mediaAssets(List<String> ids, String content, String ownerId, String postId) {
        List<String> normalized = ids == null ? List.of() : ids;
        if (normalized.size() > 9) {
            throw new AuthRequestException("MEDIA_TOO_MANY", "每个帖子最多上传 9 张图片");
        }
        if (new LinkedHashSet<>(normalized).size() != normalized.size()) {
            throw new AuthRequestException("MEDIA_DUPLICATE", "图片不能重复添加");
        }
        LinkedHashSet<String> inlineIds = new LinkedHashSet<>();
        Matcher images = Pattern.compile("!\\[[^\\]]*\\]\\(\\s*<?([^\\s)>]+)>?(?:\\s+[^)]*)?\\)").matcher(content);
        while (images.find()) {
            String url = images.group(1);
            java.net.URI uri;
            try { uri = java.net.URI.create(url); }
            catch (IllegalArgumentException ignored) { continue; }
            String path = uri.getPath();
            if (path == null || !path.startsWith("/media/")) continue;
            String key = path.substring("/media/".length());
            if (key.isBlank() || key.contains("/")) continue;
            if (!url.equals("/media/" + key) && !url.equals(storageStrategy.getUrl(key))) continue;
            MediaAsset asset = mediaAssetRepository.findByStorageKey(key)
                    .orElseThrow(() -> new AuthRequestException("MEDIA_NOT_FOUND", "图片资源不存在或已失效"));
            if (!normalized.contains(asset.getId())) inlineIds.add(asset.getId());
        }
        LinkedHashSet<String> allIds = new LinkedHashSet<>(normalized);
        allIds.addAll(inlineIds);
        Map<String, MediaAsset> assets = mediaAssetRepository.findAllByIdForUpdate(allIds).stream()
                .collect(Collectors.toMap(MediaAsset::getId, asset -> asset));
        Set<String> currentIds = postId == null ? Set.of() : postMediaRepository.findAllByPostId(postId).stream()
                .map(PostMedia::getAssetId).collect(Collectors.toSet());
        for (String id : allIds) {
            MediaAsset asset = assets.get(id);
            if (asset == null || asset.getStatus() == MediaAssetStatus.DELETED) {
                throw new AuthRequestException("MEDIA_NOT_FOUND", "图片资源不存在或已失效");
            }
            if (!ownerId.equals(asset.getOwnerId())) {
                throw new ForbiddenException("不能使用其他用户上传的图片");
            }
            if (asset.getStatus() == MediaAssetStatus.ATTACHED && !currentIds.contains(id)) {
                throw new AuthRequestException("MEDIA_ALREADY_ATTACHED", "图片已经关联其他帖子");
            }
        }
        return new ValidatedMedia(normalized.stream().map(assets::get).toList(), inlineIds.stream().map(assets::get).toList());
    }

    private record ValidatedMedia(List<MediaAsset> gallery, List<MediaAsset> inline) {
        List<MediaAsset> all() {
            return java.util.stream.Stream.concat(gallery.stream(), inline.stream()).toList();
        }
    }

    private void replaceMedia(String postId, List<PostMedia> previous, ValidatedMedia validated) {
        List<MediaAsset> next = validated.all();
        Set<String> nextIds = next.stream().map(MediaAsset::getId).collect(Collectors.toSet());
        Map<String, MediaAsset> previousAssets = mediaAssetRepository.findAllByIdForUpdate(previous.stream().map(PostMedia::getAssetId).toList()).stream()
                .collect(Collectors.toMap(MediaAsset::getId, asset -> asset));
        previousAssets.values().stream().filter(asset -> !nextIds.contains(asset.getId())).forEach(MediaAsset::markDeleted);
        LocalDateTime now = LocalDateTime.now();
        next.forEach(asset -> asset.attach(now));
        mediaAssetRepository.saveAll(previousAssets.values());
        mediaAssetRepository.saveAll(next);
        postMediaRepository.deleteByPostId(postId);
        postMediaRepository.saveAll(java.util.stream.IntStream.range(0, next.size())
                .mapToObj(index -> index < validated.gallery().size()
                        ? PostMedia.create(postId, next.get(index).getId(), index, now)
                        : PostMedia.inline(postId, next.get(index).getId(), index, now))
                .toList());
    }
}
