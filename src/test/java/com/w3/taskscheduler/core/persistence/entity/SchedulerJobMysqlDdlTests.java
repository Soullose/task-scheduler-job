package com.w3.taskscheduler.core.persistence.entity;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.regex.Pattern;

import org.hibernate.boot.Metadata;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistry;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.cfg.AvailableSettings;
import org.hibernate.cfg.JdbcSettings;
import org.hibernate.tool.schema.internal.SchemaCreatorImpl;
import org.junit.jupiter.api.Test;

/**
 * MySQL 建表 DDL：{@code trigger} / {@code interval} 都是保留字，
 * 未加引号时 {@code ddl-auto: update} 在表不存在时会因语法错误建表失败。
 */
class SchedulerJobMysqlDdlTests {

    @Test
    void createTableQuotesMysqlReservedColumns() {
        StandardServiceRegistry registry = new StandardServiceRegistryBuilder()
                .applySetting(AvailableSettings.DIALECT, "org.hibernate.dialect.MySQLDialect")
                .applySetting(JdbcSettings.ALLOW_METADATA_ON_BOOT, "false")
                .build();
        try {
            Metadata metadata = new MetadataSources(registry)
                    .addAnnotatedClass(SchedulerJobPO.class)
                    .buildMetadata();
            List<String> commands = new SchemaCreatorImpl(registry).generateCreationCommands(metadata, false);
            String ddl = String.join("\n", commands);

            assertTrue(ddl.contains("`trigger`"), () -> "trigger 列必须加反引号，实际 DDL:\n" + ddl);
            assertTrue(ddl.contains("`interval`"), () -> "interval 列必须加反引号，实际 DDL:\n" + ddl);
            assertFalse(
                    Pattern.compile("(?<![`\\w])trigger\\s+varchar").matcher(ddl).find(),
                    () -> "存在未加引号的 trigger 列，实际 DDL:\n" + ddl
            );
        } finally {
            StandardServiceRegistryBuilder.destroy(registry);
        }
    }
}
