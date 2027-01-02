package org.aprsdroid.app.data.local

// Frozen from Room's v8 export. Index names from renamed tables remain in scope until DROP.
internal val tablesV8 = listOf(
    "CREATE TABLE `posts` (`_id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `ts` INTEGER, `type` INTEGER, `status` TEXT, `message` TEXT, `call` TEXT COLLATE NOCASE)",
    "CREATE TABLE `stations` (`_id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `ts` INTEGER, `call` TEXT, `lat` INTEGER, `lon` INTEGER, `speed` INTEGER, `course` INTEGER, `alt` INTEGER, `symbol` TEXT, `comment` TEXT, `origin` TEXT, `qrg` TEXT, `flags` INTEGER, `phg` TEXT, `rng` REAL)",
    "CREATE TABLE `positions` (`_id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `ts` INTEGER, `call` TEXT, `lat` INTEGER, `lon` INTEGER)",
    "CREATE TABLE `messages` (`_id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `ts` INTEGER, `retrycnt` INTEGER, `call` TEXT, `msgid` TEXT, `type` INTEGER, `text` TEXT, `peer_key` TEXT)",
)

internal val indexesV8 = listOf(
    "CREATE INDEX `idx_posts_call` ON `posts` (`call`)",
    "CREATE INDEX `idx_posts_call_ts` ON `posts` (`call` ASC, `ts` DESC)",
    "CREATE INDEX `idx_posts_ts` ON `posts` (`ts` DESC)",
    "CREATE UNIQUE INDEX `idx_stations_call` ON `stations` (`call`)",
    "CREATE INDEX `idx_stations_lat` ON `stations` (`lat`)",
    "CREATE INDEX `idx_stations_lon` ON `stations` (`lon`)",
    "CREATE INDEX `idx_stations_ts` ON `stations` (`ts`)",
    "CREATE INDEX `idx_positions_ts` ON `positions` (`ts`)",
    "CREATE INDEX `idx_messages_peer` ON `messages` (`peer_key`)",
    "CREATE INDEX `idx_messages_dedup` ON `messages` (`peer_key`, `type`, `msgid`, `ts`)",
    "CREATE INDEX `idx_messages_type` ON `messages` (`type`)",
)
