package com.kuros.kurosbackend.post.service;

import com.kuros.kurosbackend.media.repository.MediaAssetRepository;
import com.kuros.kurosbackend.media.storage.StorageStrategy;
import com.kuros.kurosbackend.post.api.CreatePostRequest;
import com.kuros.kurosbackend.post.api.PostDetailContent;
import com.kuros.kurosbackend.post.api.PostDetailResponse;
import com.kuros.kurosbackend.post.domain.CommunityPost;
import com.kuros.kurosbackend.post.domain.PostType;
import com.kuros.kurosbackend.post.domain.PostStatus;
import com.kuros.kurosbackend.post.repository.CommunityPostRepository;
import com.kuros.kurosbackend.post.repository.ContentTagRepository;
import com.kuros.kurosbackend.post.repository.PostMediaRepository;
import com.kuros.kurosbackend.shared.cache.CacheNames;
import com.kuros.kurosbackend.shared.cache.TwoLevelCache;
import com.kuros.kurosbackend.shared.lock.DistributedLock;
import com.kuros.kurosbackend.user.client.UserDirectoryFacade;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PostEditCachedResponseTest {
    @Test
    void successfulEditResponseContainsSavedContentWhenDetailCacheIsWarm() {
        CommunityPost post = CommunityPost.publish("author", PostType.GENERAL, "category", "old title", "old excerpt", "old body", LocalDateTime.now());
        CommunityPostRepository posts = mock(CommunityPostRepository.class);
        PostMediaRepository media = mock(PostMediaRepository.class);
        MediaAssetRepository assets = mock(MediaAssetRepository.class);
        when(posts.findById(post.getId())).thenReturn(Optional.of(post));
        when(posts.findByIdAndStatus(post.getId(), PostStatus.PUBLISHED)).thenReturn(Optional.of(post));

        CacheManager l1 = new ConcurrentMapCacheManager(CacheNames.POST_DETAIL);
        @SuppressWarnings("unchecked") ObjectProvider<CacheManager> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(l1);
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        TwoLevelCache cache = new TwoLevelCache(provider, redis, mock(DistributedLock.class), "caffeine", 60, 30, 3, 0, 0, 600, 2);
        PostDetailContent oldContent = new PostDetailContent(post.getId(), PostType.GENERAL, "category", "old title", "old excerpt", "old body", null, post.getPublishedAt(), 0, 0, List.of(), null, List.of());
        l1.getCache(CacheNames.POST_DETAIL).put(post.getId(), oldContent);

        PostInteractionCountReader counts = mock(PostInteractionCountReader.class);
        when(counts.readForPost(anyString(), any(), any())).thenReturn(new PostInteractionCounts(3, 4));
        CommunityPostService details = new CommunityPostService(posts, media, assets, mock(UserDirectoryFacade.class), cache, counts, mock(PlatformTransactionManager.class), "http://localhost");
        PostPublishingService publishing = new PostPublishingService(posts, mock(ContentTagRepository.class), details, assets, media, cache, mock(Counter.class), mock(Timer.class), mock(ApplicationEventPublisher.class), mock(StorageStrategy.class));
        CreatePostRequest request = new CreatePostRequest("GENERAL", "category", "new title", "new excerpt", "new body", List.of(), List.of());

        TransactionSynchronizationManager.initSynchronization();
        try {
            PostDetailResponse response = publishing.update(post.getId(), "author", request);
            assertThat(post.getTitle()).isEqualTo("new title");
            verify(posts).save(post);
            assertThat(l1.getCache(CacheNames.POST_DETAIL).get(post.getId()).get()).isSameAs(oldContent);
            verifyNoInteractions(redis);
            List<TransactionSynchronization> callbacks = TransactionSynchronizationManager.getSynchronizations();
            assertThat(callbacks).hasSize(1);
            callbacks.forEach(TransactionSynchronization::afterCommit);
            assertThat(l1.getCache(CacheNames.POST_DETAIL).get(post.getId())).isNull();
            org.junit.jupiter.api.Assertions.assertAll(
                    () -> assertThat(response.title()).as("successful edit response title").isEqualTo("new title"),
                    () -> assertThat(response.excerpt()).isEqualTo("new excerpt"),
                    () -> assertThat(response.content()).as("successful edit response body").isEqualTo("new body"),
                    () -> assertThat(response.likeCount()).isEqualTo(3),
                    () -> assertThat(response.favoriteCount()).isEqualTo(4));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }
}
