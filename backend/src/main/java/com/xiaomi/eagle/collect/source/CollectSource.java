package com.xiaomi.eagle.collect.source;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * 受控评论采集来源（数据库维护的那一半）。
 *
 * <p>为什么要有这张表：来源原先只能写在 {@code eagle.collect.v3.sources} 里，改一个地址要重启，
 * 试抓更做不到。维护人员需要在页面上配置「这个名字的来源指向哪个地址、属于哪个平台、能不能用」，
 * 并且让手动采集、定时计划、试抓读同一份定义——三处各读一份配置，迟早出现「页面显示 A、实际抓 B」。
 *
 * <p>与配置来源的关系：配置里登记的来源仍然有效，但在列表里标成只读（{@code builtin=true}），
 * 不允许在页面上改。数据库来源的平台绑定唯一（见 {@code uk_collect_source_platform}）：
 * 同一平台只能有一个启用的来源，否则「这个平台到底抓哪里」就没有答案。
 */
@Getter
@Setter
@Entity
@Table(name = "collect_source",
        uniqueConstraints = {
                @UniqueConstraint(name = "uk_collect_source_code", columnNames = {"code"}),
                @UniqueConstraint(name = "uk_collect_source_platform", columnNames = {"platform"})
        },
        indexes = @Index(name = "idx_collect_source_enabled", columnList = "enabled"))
public class CollectSource {

    /** 普通 HTTP 评论接口：按目标模板请求，返回 JSON。 */
    public static final String TYPE_HTTP = "HTTP";
    /** 内置样本源（MOCK）；只允许配置来源使用，页面新增不允许选它。 */
    public static final String TYPE_MOCK = "MOCK";

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 稳定来源标识：写进任务与归档的 source 列，创建后不允许改。 */
    @Column(nullable = false, length = 40)
    private String code;

    /** 显示名，给人看。 */
    @Column(nullable = false, length = 80)
    private String name;

    /** 绑定平台；大小写不敏感比较，入库统一大写。 */
    @Column(nullable = false, length = 32)
    private String platform;

    @Column(name = "source_type", nullable = false, length = 16)
    private String sourceType = TYPE_HTTP;

    /** 允许的目标前缀；目标必须落在它下面。 */
    @Column(name = "base_url", length = 512)
    private String baseUrl;

    /** 目标模板，支持 {sku} 与可选 {date}；分页参数由采集器追加。 */
    @Column(name = "target_template", length = 1024)
    private String targetTemplate;

    @Column(nullable = false)
    private Boolean enabled = Boolean.TRUE;

    /** 配置版本：每次保存 +1，批次/任务按此追溯「排队时用的是哪一版地址」。 */
    @Column(name = "config_version", nullable = false)
    private Integer configVersion = 1;

    @Column(name = "updated_by", length = 64)
    private String updatedBy;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();

    /** 备注：为什么这么配、谁批的，排障时比时间戳有用。 */
    @Column(columnDefinition = "TEXT")
    private String note;
}
