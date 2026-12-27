INSERT INTO users (name, email)
SELECT 'user_' || g, 'user' || g || '@test.local'
FROM generate_series(1, 250) AS g
WHERE NOT EXISTS (SELECT 1 FROM users);
INSERT INTO longtext_t (id, body) VALUES (1, repeat('x', 3000))
ON CONFLICT (id) DO NOTHING;