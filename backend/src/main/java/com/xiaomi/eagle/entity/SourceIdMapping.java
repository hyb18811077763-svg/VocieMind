package com.xiaomi.eagle.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * 来源字符串 ID 与本地数字主键的持久映射。
 *
 * <p>唯一键为“实体类型 + 来源字符串 ID”，保证重复导入时仍指向同一条本地记录。
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "cfg_source_id_map", uniqueConstraints = @UniqueConstraint(
        name = "uk_source_entity_id", columnNames = {"entity_type", "source_id"}))
public class SourceIdMapping {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** COMPANY / BRAND / CATEGORY / PRODUCT / TAG / CHANNEL / COMMENT */
    @Column(name = "entity_type", nullable = false, length = 32)
    private String entityType;

    /** 来源数据包中的稳定字符串 ID */
    @Column(name = "source_id", nullable = false, length = 128)
    private String sourceId;

    /** 本地实体数字主键 */
    @Column(name = "local_id", nullable = false)
    private Long localId;
}
