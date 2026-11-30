-- CDC 索引失败任务表（Issue #208：CDC 失败记录与重放）。
-- 参考 V18 interaction_failures：索引处理在有限次重试后仍失败时落库，管理员查待重放列表并按当前 DB 状态重放。
--
-- 按 postId 记录而非按消息记录：一条 CDC 变更可能影响多篇帖子（如批量改标签），而重放的最小单位是
-- 「一篇帖子的当前状态」（回源读 DB 当前态、查不到则删文档），故每篇受影响的 postId 一行，重放逐篇进行。
CREATE TABLE post_cdc_failures (
    post_id VARCHAR(36) NOT NULL PRIMARY KEY,
    table_name VARCHAR(64) NOT NULL,
    type VARCHAR(16) NOT NULL,
    error_type VARCHAR(255) NOT NULL,
    reconsume_times INT NOT NULL,
    status VARCHAR(16) NOT NULL,
    occurred_at TIMESTAMP NOT NULL,
    updated_at TIMESTAMP NOT NULL
);
CREATE INDEX idx_post_cdc_failures_status ON post_cdc_failures (status, updated_at);
