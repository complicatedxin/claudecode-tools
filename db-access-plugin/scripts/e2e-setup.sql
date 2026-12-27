CREATE DATABASE IF NOT EXISTS db_access_test CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
USE db_access_test;
CREATE TABLE IF NOT EXISTS users (
  id INT AUTO_INCREMENT PRIMARY KEY,
  name VARCHAR(50) NOT NULL COMMENT 'user name',
  email VARCHAR(100) DEFAULT NULL COMMENT 'email',
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
  KEY idx_name (name)
) ENGINE=InnoDB COMMENT='E2E test users';
CREATE TABLE IF NOT EXISTS audit_log (
  id INT AUTO_INCREMENT PRIMARY KEY,
  msg VARCHAR(200)
) ENGINE=InnoDB COMMENT='write-blacklisted test table';
CREATE TABLE IF NOT EXISTS longtext_t (
  id INT PRIMARY KEY,
  body TEXT
) ENGINE=InnoDB COMMENT='cell truncation test';