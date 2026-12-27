USE db_access_test;
INSERT INTO users (name, email)
WITH RECURSIVE seq AS (SELECT 1 AS n UNION ALL SELECT n + 1 FROM seq WHERE n < 250)
SELECT CONCAT('user_', n), CONCAT('user', n, '@test.local') FROM seq;
INSERT IGNORE INTO longtext_t (id, body) VALUES (1, REPEAT('x', 3000));