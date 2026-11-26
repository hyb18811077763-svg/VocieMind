package com.xiaomi.eagle.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 标签（四级体系）。
 *
 * <p>一级模块（产品 / 销售 / 服务受众 / 品牌宣传）→ 二级细分 → 三级评价对象（通常不带情感）→ 四级正 / 负向。
 */
@Data
@NoArgsConstructor
@Entity
@Table(name = "dim_tag", indexes = @Index(name = "idx_tag_level", columnList = "level"))
public class Tag {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 64)
    private String name;

    /** 层级 1~4 */
    @Column(nullable = false)
    private Integer level;

    /** 父标签 ID */
    @Column(name = "parent_id")
    private Long parentId;

    /** 四级标签极性：POSITIVE / NEGATIVE / NONE */
    @Column(length = 16)
    private String polarity = "NONE";

    public Tag(String name, Integer level, Long parentId, String polarity) {
        this.name = name;
        this.level = level;
        this.parentId = parentId;
        this.polarity = polarity;
    }
}
