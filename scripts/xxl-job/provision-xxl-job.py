#!/usr/bin/env python3
"""
VoiceMind V2.1 调度库与 Spark 执行台账幂等初始化脚本。
1. 在业务库 voicemind_v3 中幂等建表 spark_gov_job_run（供 voicemind-spark-executor validate 校验与执行权登记）。
2. 在独立调度库 xxl_job 中创建最小权限账号 xxl_job_user（仅授权 xxl_job.*），并幂等写入：
   - 3 个执行器组：voicemind-report-executor / voicemind-backend-executor / voicemind-spark-executor
   - 5 个调度作业：周报创建、周报数据就绪巡检、采集周期扫描、正式投影对账、Spark 归档治理
   - 0 个定时日报作业（日报仅保留用户在 AI 助手内按需生成）
"""
import hashlib
import os
import subprocess
import sys

MYSQL_CONTAINER = os.environ.get("VOICEMIND_MYSQL_CONTAINER", "voicemind-infra-mysql-1")
BIZ_DB = os.environ.get("VOICEMIND_MYSQL_DB", "voicemind_v3")
XXL_DB = os.environ.get("VOICEMIND_XXL_DB", "xxl_job")
XXL_USER = os.environ.get("VOICEMIND_XXL_DB_USER", "xxl_job_user")
XXL_PASS = os.environ.get("VOICEMIND_XXL_DB_PASSWORD", "xxl_job_pass_20261206")
XXL_ADMIN_PASS = os.environ.get("VOICEMIND_XXL_ADMIN_PASSWORD", "voicemind_xxl_2026")


def build_sql() -> str:
    admin_md5 = hashlib.md5(XXL_ADMIN_PASS.encode("utf-8")).hexdigest()
    stmts = [
        f"CREATE DATABASE IF NOT EXISTS `{BIZ_DB}` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;",
        f"USE `{BIZ_DB}`;",
        """CREATE TABLE IF NOT EXISTS `spark_gov_job_run` (
            `id` BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
            `archive_watermark` VARCHAR(128) NOT NULL,
            `status` VARCHAR(40) NOT NULL,
            `gov_version` BIGINT NULL,
            `partition_rows` BIGINT NULL,
            `hive_partition_verified` TINYINT(1) NOT NULL DEFAULT 0,
            `lease_owner` VARCHAR(96) NULL,
            `lease_until` DATETIME(6) NULL,
            `error_code` VARCHAR(64) NULL,
            `error_message` VARCHAR(500) NULL,
            `started_at` DATETIME(6) NOT NULL,
            `finished_at` DATETIME(6) NULL,
            `updated_at` DATETIME(6) NOT NULL,
            KEY `idx_spark_gov_status_lease` (`status`, `lease_until`),
            KEY `idx_spark_gov_watermark` (`archive_watermark`, `status`)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;""",
        f"CREATE DATABASE IF NOT EXISTS `{XXL_DB}` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;",
        f"CREATE USER IF NOT EXISTS '{XXL_USER}'@'%' IDENTIFIED BY '{XXL_PASS}';",
        f"ALTER USER '{XXL_USER}'@'%' IDENTIFIED BY '{XXL_PASS}';",
        f"GRANT ALL PRIVILEGES ON `{XXL_DB}`.* TO '{XXL_USER}'@'%';",
        "FLUSH PRIVILEGES;",
        f"USE `{XXL_DB}`;",
        # 调度中心元数据表（贴合 2.4.1 Mapper 字段契约）
        """CREATE TABLE IF NOT EXISTS `xxl_job_group` (
            `id` INT NOT NULL AUTO_INCREMENT PRIMARY KEY,
            `app_name` VARCHAR(64) NOT NULL,
            `title` VARCHAR(64) NOT NULL,
            `address_type` TINYINT NOT NULL DEFAULT 0,
            `address_list` TEXT NULL,
            `update_time` DATETIME NULL
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;""",
        """CREATE TABLE IF NOT EXISTS `xxl_job_registry` (
            `id` INT NOT NULL AUTO_INCREMENT PRIMARY KEY,
            `registry_group` VARCHAR(50) NOT NULL,
            `registry_key` VARCHAR(255) NOT NULL,
            `registry_value` VARCHAR(255) NOT NULL,
            `update_time` DATETIME NULL,
            KEY `idx_reg_gkv` (`registry_group`, `registry_key`, `registry_value`)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;""",
        """CREATE TABLE IF NOT EXISTS `xxl_job_info` (
            `id` INT NOT NULL AUTO_INCREMENT PRIMARY KEY,
            `job_group` INT NOT NULL,
            `job_desc` VARCHAR(255) NOT NULL,
            `add_time` DATETIME NULL,
            `update_time` DATETIME NULL,
            `author` VARCHAR(64) NULL,
            `alarm_email` VARCHAR(255) NULL,
            `schedule_type` VARCHAR(50) NOT NULL DEFAULT 'NONE',
            `schedule_conf` VARCHAR(128) NULL,
            `misfire_strategy` VARCHAR(50) NOT NULL DEFAULT 'DO_NOTHING',
            `executor_route_strategy` VARCHAR(50) NULL,
            `executor_handler` VARCHAR(255) NULL,
            `executor_param` VARCHAR(512) NULL,
            `executor_block_strategy` VARCHAR(50) NULL,
            `executor_timeout` INT NOT NULL DEFAULT 0,
            `executor_fail_retry_count` INT NOT NULL DEFAULT 0,
            `glue_type` VARCHAR(50) NOT NULL,
            `glue_source` MEDIUMTEXT NULL,
            `glue_remark` VARCHAR(128) NULL,
            `glue_updatetime` DATETIME NULL,
            `child_jobid` VARCHAR(255) NULL,
            `trigger_status` TINYINT NOT NULL DEFAULT 0,
            `trigger_last_time` BIGINT NOT NULL DEFAULT 0,
            `trigger_next_time` BIGINT NOT NULL DEFAULT 0
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;""",
        """CREATE TABLE IF NOT EXISTS `xxl_job_log` (
            `id` BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
            `job_group` INT NOT NULL,
            `job_id` INT NOT NULL,
            `executor_address` VARCHAR(255) NULL,
            `executor_handler` VARCHAR(255) NULL,
            `executor_param` VARCHAR(512) NULL,
            `executor_sharding_param` VARCHAR(20) NULL,
            `executor_fail_retry_count` INT NOT NULL DEFAULT 0,
            `trigger_time` DATETIME NULL,
            `trigger_code` INT NOT NULL,
            `trigger_msg` TEXT NULL,
            `handle_time` DATETIME NULL,
            `handle_code` INT NOT NULL,
            `handle_msg` TEXT NULL,
            `alarm_status` TINYINT NOT NULL DEFAULT 0,
            KEY `idx_log_trig_time` (`trigger_time`),
            KEY `idx_log_handle_code` (`handle_code`)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;""",
        """CREATE TABLE IF NOT EXISTS `xxl_job_log_report` (
            `id` INT NOT NULL AUTO_INCREMENT PRIMARY KEY,
            `trigger_day` DATETIME NULL,
            `running_count` INT NOT NULL DEFAULT 0,
            `suc_count` INT NOT NULL DEFAULT 0,
            `fail_count` INT NOT NULL DEFAULT 0,
            UNIQUE KEY `uk_log_report_day` (`trigger_day`)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;""",
        """CREATE TABLE IF NOT EXISTS `xxl_job_logglue` (
            `id` INT NOT NULL AUTO_INCREMENT PRIMARY KEY,
            `job_id` INT NOT NULL,
            `glue_type` VARCHAR(50) NULL,
            `glue_source` MEDIUMTEXT NULL,
            `glue_remark` VARCHAR(128) NOT NULL,
            `add_time` DATETIME NULL,
            `update_time` DATETIME NULL
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;""",
        """CREATE TABLE IF NOT EXISTS `xxl_job_user` (
            `id` INT NOT NULL AUTO_INCREMENT PRIMARY KEY,
            `username` VARCHAR(50) NOT NULL,
            `password` VARCHAR(50) NOT NULL,
            `role` TINYINT NOT NULL,
            `permission` VARCHAR(255) NULL,
            UNIQUE KEY `uk_xxl_username` (`username`)
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;""",
        """CREATE TABLE IF NOT EXISTS `xxl_job_lock` (
            `lock_name` VARCHAR(50) NOT NULL PRIMARY KEY
        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;""",
        "INSERT IGNORE INTO `xxl_job_lock` (`lock_name`) VALUES ('schedule_lock');",
        f"""INSERT INTO `xxl_job_user` (`id`, `username`, `password`, `role`, `permission`)
            VALUES (1, 'admin', '{admin_md5}', 1, NULL)
            ON DUPLICATE KEY UPDATE `password` = VALUES(`password`), `role` = 1;""",
    ]

    groups = [
        (1, "voicemind-report-executor", "VoiceMind周报调度器"),
        (2, "voicemind-backend-executor", "VoiceMind采集与对账器"),
        (3, "voicemind-spark-executor", "VoiceMind治理执行器"),
    ]
    for gid, app_name, title in groups:
        stmts.append(
            f"""INSERT INTO `xxl_job_group` (`id`, `app_name`, `title`, `address_type`, `address_list`, `update_time`)
                VALUES ({gid}, '{app_name}', '{title}', 0, NULL, NOW())
                ON DUPLICATE KEY UPDATE `app_name` = VALUES(`app_name`), `title` = VALUES(`title`),
                `address_type` = 0, `update_time` = NOW();"""
        )

    # 只登记本次交付的作业。旧调度项由运维核对归属后停用。
    jobs = [
        # (id, group, desc, sched_type, sched_conf, handler, param, block_strategy, timeout_sec, retry)
        (1, 1, "VoiceMind周报周期提交", "CRON", "0 30 7 ? * MON", "voicemindWeeklyReportJob", "", "SERIAL_EXECUTION", 120, 1),
        (2, 1, "VoiceMind周报数据就绪巡检", "FIX_RATE", "30", "voicemindWeeklyReadinessJob", "", "DISCARD_LATER", 60, 0),
        (3, 2, "VoiceMind采集周期扫描", "FIX_RATE", "60", "voicemindCollectScheduleJob", "", "DISCARD_LATER", 90, 0),
        (4, 2, "VoiceMind正式投影周期对账", "CRON", "0 20 3 1 * ?", "voicemindOfficialReconcileJob", "", "SERIAL_EXECUTION", 300, 1),
        (5, 3, "VoiceMind归档Spark治理与Hive分区注册", "CRON", "0 0 */2 * * ?", "voicemindSparkGovernanceJob", "", "SERIAL_EXECUTION", 900, 0),
    ]
    for jid, jgroup, desc, stype, sconf, handler, param, block, timeout_s, retry in jobs:
        stmts.append(
            f"""INSERT INTO `xxl_job_info` (
                `id`, `job_group`, `job_desc`, `add_time`, `update_time`, `author`, `alarm_email`,
                `schedule_type`, `schedule_conf`, `misfire_strategy`, `executor_route_strategy`,
                `executor_handler`, `executor_param`, `executor_block_strategy`, `executor_timeout`,
                `executor_fail_retry_count`, `glue_type`, `glue_source`, `glue_remark`, `glue_updatetime`,
                `child_jobid`, `trigger_status`, `trigger_last_time`, `trigger_next_time`
            ) VALUES (
                {jid}, {jgroup}, '{desc}', NOW(), NOW(), 'voicemind-ops', '',
                '{stype}', '{sconf}', 'DO_NOTHING', 'FIRST',
                '{handler}', '{param}', '{block}', {timeout_s},
                {retry}, 'BEAN', '', 'BEAN模式', NOW(),
                '', 0, 0, 0
            ) ON DUPLICATE KEY UPDATE
                `job_group` = VALUES(`job_group`),
                `job_desc` = VALUES(`job_desc`),
                `schedule_type` = VALUES(`schedule_type`),
                `schedule_conf` = VALUES(`schedule_conf`),
                `executor_route_strategy` = VALUES(`executor_route_strategy`),
                `executor_handler` = VALUES(`executor_handler`),
                `executor_block_strategy` = VALUES(`executor_block_strategy`),
                `executor_timeout` = VALUES(`executor_timeout`),
                `executor_fail_retry_count` = VALUES(`executor_fail_retry_count`),
                `update_time` = NOW();"""
        )
    return "\n".join(stmts)


def main() -> int:
    sql_payload = build_sql()
    cmd = [
        "docker", "exec", "-i", MYSQL_CONTAINER,
        "sh", "-c", 'mysql --default-character-set=utf8mb4 -uroot -p"$MYSQL_ROOT_PASSWORD"'
    ]
    proc = subprocess.run(cmd, input=sql_payload.encode("utf-8"), capture_output=True)
    if proc.returncode != 0:
        sys.stderr.write(proc.stderr.decode("utf-8", errors="replace"))
        return proc.returncode
    print(f"Provisioned {BIZ_DB}.spark_gov_job_run and {XXL_DB} (3 executor groups, 5 jobs, 0 daily jobs).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
