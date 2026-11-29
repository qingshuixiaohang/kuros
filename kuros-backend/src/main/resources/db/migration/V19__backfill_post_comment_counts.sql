UPDATE posts
SET comment_count = (
    SELECT COUNT(*)
    FROM comments
    WHERE comments.post_id = posts.id AND comments.status = 'NORMAL'
);
