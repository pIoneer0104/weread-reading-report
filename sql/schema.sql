-- 阅读画像报告 · 数据库初始化脚本
-- 执行方式：mysql -uroot -p < schema.sql
-- 说明：八张表（六张业务表 + 两张内容特征表），对应蓝图 v0.5 第 04 章

CREATE DATABASE IF NOT EXISTS reading_report
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_0900_ai_ci;

USE reading_report;

-- ---------------------------------------------------------------
-- 1. 用户与凭证
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `user` (
  `id`             BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `vid`            VARCHAR(64)     NOT NULL                COMMENT '微信读书用户 vid',
  `nickname`       VARCHAR(64)              DEFAULT NULL   COMMENT '昵称',
  `api_key_cipher` VARCHAR(512)    NOT NULL                COMMENT 'API Key 密文（AES 加密后 Base64）',
  `created_at`     DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at`     DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_vid` (`vid`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '用户与凭证';

-- ---------------------------------------------------------------
-- 2. 书籍基础信息
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `book` (
  `id`         BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `book_id`    VARCHAR(64)     NOT NULL                COMMENT '微信读书 bookId',
  `title`      VARCHAR(255)    NOT NULL                COMMENT '书名',
  `author`     VARCHAR(128)             DEFAULT NULL   COMMENT '作者',
  `category`   VARCHAR(64)              DEFAULT NULL   COMMENT '分类',
  `cover_url`  VARCHAR(512)             DEFAULT NULL   COMMENT '封面地址',
  `total_words` INT UNSIGNED            DEFAULT NULL   COMMENT '总字数',
  `created_at` DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_book_id` (`book_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '书籍基础信息';

-- ---------------------------------------------------------------
-- 3. 书籍内容元信息（缓存层）
--    内容接口按书调用，77 本就是一串连续请求，抓一次落库长期复用
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `book_meta` (
  `id`                BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `book_id`           VARCHAR(64)     NOT NULL                COMMENT '微信读书 bookId',
  `intro`             TEXT                     DEFAULT NULL   COMMENT '官方简介',
  `word_count`        INT UNSIGNED             DEFAULT NULL   COMMENT '总字数',
  `chapter_count`     INT UNSIGNED             DEFAULT NULL   COMMENT '章节数',
  `avg_chapter_words` INT UNSIGNED             DEFAULT NULL   COMMENT '平均章节字数',
  `is_anthology`      TINYINT(1)      NOT NULL DEFAULT 0      COMMENT '是否短篇集：章节数≥8 且 均章字数<8000 且 方差小',
  `rating`            DECIMAL(4,1)             DEFAULT NULL   COMMENT '推荐值百分比 0-100',
  `fetched_at`        DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '抓取时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_book_id` (`book_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '书籍内容元信息（缓存）';

-- ---------------------------------------------------------------
-- 4. 书籍内容特征（模型抽取结果，可复用、可人工修正、可按版本重跑）
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `book_feature` (
  `id`              BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `book_id`         VARCHAR(64)     NOT NULL                COMMENT '微信读书 bookId',
  `perspective`     VARCHAR(128)             DEFAULT NULL   COMMENT '作者视角，如「女性第一人称」「全知第三人称」',
  `themes`          JSON                     DEFAULT NULL   COMMENT '主题标签数组',
  `tone`            VARCHAR(128)             DEFAULT NULL   COMMENT '情感基调',
  `length_type`     VARCHAR(32)              DEFAULT NULL   COMMENT '文本形态：短章 / 中篇 / 长篇 / 短篇集 / 合集',
  `motif_tags`      JSON                     DEFAULT NULL   COMMENT '隐性母题标签数组',
  `evidence`        JSON                     DEFAULT NULL   COMMENT '证据字段（简介/章节/划线原文片段）',
  `extract_version` VARCHAR(16)     NOT NULL DEFAULT 'v1'     COMMENT '抽取口径版本，改 prompt 后按版本重跑',
  `extracted_at`    DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_book_id` (`book_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '书籍内容特征向量';

-- ---------------------------------------------------------------
-- 5. 书架 + 阅读进度
--    不建外键：数据来自第三方 API 批量同步，靠索引保证查询效率即可
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `shelf_item` (
  `id`               BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `user_id`          BIGINT UNSIGNED NOT NULL,
  `book_id`          VARCHAR(64)     NOT NULL,
  `reading_progress` TINYINT UNSIGNED        DEFAULT NULL COMMENT '阅读进度百分比 0-100（接口实测为整数）',
  `marked_status`    TINYINT UNSIGNED        DEFAULT NULL COMMENT '实测取值：2=在读 4=读完',
  `ever_read`        TINYINT(1)      NOT NULL DEFAULT 0   COMMENT '是否打开过（区分「未翻开」与「读了一点」）',
  `ever_finished`    TINYINT(1)      NOT NULL DEFAULT 0   COMMENT '是否读完（shareInfo.finishReadingBookIds 权威名单）',
  `last_read_at`     DATETIME                 DEFAULT NULL COMMENT '最近阅读时间（readUpdateTime）',
  `shelf_ref_at`     DATETIME                 DEFAULT NULL COMMENT 'refTime 原始值；未读过的书即加入书架时间',
  `finish_at`        DATETIME                 DEFAULT NULL COMMENT '读完时间',
  `read_time_seconds` INT UNSIGNED            DEFAULT NULL COMMENT '本书累计阅读秒数（/book/readinfo）',
  `note_count`       INT UNSIGNED    NOT NULL DEFAULT 0   COMMENT '想法数',
  `bookmark_count`   INT UNSIGNED    NOT NULL DEFAULT 0   COMMENT '划线数',
  `is_top`           TINYINT(1)      NOT NULL DEFAULT 0   COMMENT '是否置顶',
  `is_secret`        TINYINT(1)      NOT NULL DEFAULT 0   COMMENT '是否私密阅读',
  `synced_at`        DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '本次同步时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_user_book` (`user_id`, `book_id`),
  KEY `idx_user_last_read` (`user_id`, `last_read_at`),
  KEY `idx_user_unread` (`user_id`, `ever_read`, `shelf_ref_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '书架与阅读进度';

-- ---------------------------------------------------------------
-- 6. 阅读统计快照（周 / 月 / 年 / 总计）
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `read_stat` (
  `id`                BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `user_id`           BIGINT UNSIGNED NOT NULL,
  `period_type`       VARCHAR(16)     NOT NULL COMMENT 'weekly / monthly / annually / overall',
  `period_start`      DATE            NOT NULL COMMENT '周期起点，overall 用 1970-01-01',
  `total_read_time`   INT UNSIGNED    NOT NULL DEFAULT 0 COMMENT '总时长（秒）',
  `read_days`         INT UNSIGNED    NOT NULL DEFAULT 0 COMMENT '有效阅读天数',
  `day_avg_read_time` INT UNSIGNED    NOT NULL DEFAULT 0 COMMENT '日均时长（秒）',
  `listen_time`       INT UNSIGNED    NOT NULL DEFAULT 0 COMMENT '收听时长（秒）',
  `synced_at`         DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_user_period` (`user_id`, `period_type`, `period_start`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '阅读统计快照';

-- ---------------------------------------------------------------
-- 7. 24 小时时段分布（行式存储，每小时一行）
--    hour_index 存归一化后的真实小时 0-23（接口索引 0 实为 6 点，需平移）
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `prefer_time` (
  `id`          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `user_id`     BIGINT UNSIGNED NOT NULL,
  `period_type` VARCHAR(16)     NOT NULL COMMENT 'weekly / monthly / annually / overall',
  `period_start` DATE           NOT NULL,
  `hour_index`  TINYINT UNSIGNED NOT NULL COMMENT '真实小时 0-23',
  `seconds`     INT UNSIGNED    NOT NULL DEFAULT 0 COMMENT '该时段阅读秒数',
  `synced_at`   DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_user_period_hour` (`user_id`, `period_type`, `period_start`, `hour_index`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '24小时时段分布';

-- ---------------------------------------------------------------
-- 8. 生成结果：长文 JSON + 数据指纹 + 短链
--    推荐结果不单独建表，作为报告第六章存进 content_json
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `report` (
  `id`           BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `user_id`      BIGINT UNSIGNED NOT NULL,
  `report_type`  VARCHAR(32)     NOT NULL COMMENT 'persona / clock / full 等',
  `content_json` LONGTEXT                 DEFAULT NULL COMMENT '六章长文 + 推荐结果',
  `data_hash`    CHAR(64)                 DEFAULT NULL COMMENT '数据指纹，用于 24 小时缓存判定',
  `short_code`   VARCHAR(16)              DEFAULT NULL COMMENT '短链码（Base62）',
  `created_at`   DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_short_code` (`short_code`),
  KEY `idx_user_type_hash` (`user_id`, `report_type`, `data_hash`),
  KEY `idx_user_created` (`user_id`, `created_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '生成结果与短链';

-- ---------------------------------------------------------------
-- 9. 长文大纲：七章标题、要点与承接关系，可人工修改后重新生成
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `report_outline` (
  `id`          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `user_id`     BIGINT UNSIGNED NOT NULL,
  `report_id`   BIGINT UNSIGNED NOT NULL,
  `chapter_key` VARCHAR(32)     NOT NULL COMMENT 'overview / preference / timeline / clock / shelf / recommend / closing',
  `title`       VARCHAR(128)    NOT NULL COMMENT '章节标题',
  `points`      TEXT                     DEFAULT NULL COMMENT '写作要点 JSON 数组',
  `continuity`  TEXT                     DEFAULT NULL COMMENT '章节承接说明',
  `sort_order`  INT             NOT NULL DEFAULT 0,
  `created_at`  DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at`  DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_report_chapter` (`report_id`, `chapter_key`),
  KEY `idx_user_report` (`user_id`, `report_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '长文报告大纲';

-- ---------------------------------------------------------------
-- 10. 长文章节：每章生成后立即落库，便于中断续跑与人工审阅
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `report_chapter` (
  `id`                BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `user_id`           BIGINT UNSIGNED NOT NULL,
  `report_id`         BIGINT UNSIGNED NOT NULL,
  `chapter_key`       VARCHAR(32)     NOT NULL,
  `title`             VARCHAR(128)    NOT NULL,
  `content`           MEDIUMTEXT              DEFAULT NULL COMMENT '章节正文',
  `summary`           VARCHAR(512)             DEFAULT NULL COMMENT '本章结论，供下一章回扣',
  `word_count`        INT UNSIGNED    NOT NULL DEFAULT 0,
  `status`            VARCHAR(16)     NOT NULL DEFAULT 'done' COMMENT 'done / needs_review',
  `prompt_tokens`     INT UNSIGNED    NOT NULL DEFAULT 0,
  `completion_tokens` INT UNSIGNED    NOT NULL DEFAULT 0,
  `elapsed_ms`        BIGINT UNSIGNED NOT NULL DEFAULT 0,
  `created_at`        DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at`        DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_report_chapter` (`report_id`, `chapter_key`),
  KEY `idx_user_report` (`user_id`, `report_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '长文报告章节';

-- ---------------------------------------------------------------
-- 11. 模型调用日志：每次大纲 / 单章调用的 token 与耗时
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `ai_call_log` (
  `id`                BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `user_id`           BIGINT UNSIGNED NOT NULL,
  `report_id`         BIGINT UNSIGNED NOT NULL,
  `stage`             VARCHAR(32)     NOT NULL COMMENT 'outline / chapter',
  `chapter_key`       VARCHAR(32)              DEFAULT NULL,
  `prompt_tokens`     INT UNSIGNED    NOT NULL DEFAULT 0,
  `completion_tokens` INT UNSIGNED    NOT NULL DEFAULT 0,
  `elapsed_ms`        BIGINT UNSIGNED NOT NULL DEFAULT 0,
  `success`           TINYINT(1)      NOT NULL DEFAULT 1,
  `error_msg`         VARCHAR(512)             DEFAULT NULL,
  `created_at`        DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  KEY `idx_report` (`report_id`),
  KEY `idx_user_created` (`user_id`, `created_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '模型调用日志';

-- ---------------------------------------------------------------
-- 12. 分享短链：随机短码 -> 报告，默认 30 天过期，可撤销
-- ---------------------------------------------------------------
CREATE TABLE IF NOT EXISTS `share_link` (
  `id`                 BIGINT UNSIGNED NOT NULL AUTO_INCREMENT,
  `code`               VARCHAR(16)     NOT NULL COMMENT '随机短码（Base62）',
  `user_id`            BIGINT UNSIGNED NOT NULL,
  `report_id`          BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '结构化报告 ID（full）',
  `longform_report_id` BIGINT UNSIGNED NOT NULL COMMENT '长文报告 ID（longform）',
  `view_count`         INT UNSIGNED    NOT NULL DEFAULT 0,
  `expires_at`         DATETIME        NULL COMMENT '过期时间，NULL 表示不过期',
  `revoked`            TINYINT(1)      NOT NULL DEFAULT 0 COMMENT '1=已撤销',
  `created_at`         DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_code` (`code`),
  KEY `idx_user_report` (`user_id`, `longform_report_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COMMENT = '报告分享短链';
