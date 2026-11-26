package com.xiaomi.eagle.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 美妆演示数据集版本记录。
 *
 * <p>只有全部写入成功才标记 completed。用于判断重启是否跳过，以及文件/数量变化时拒绝自动清库。
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "cfg_dataset_version")
public class DatasetVersion {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(length = 32)
    private String industry;

    /** 是否为模拟数据 */
    private Boolean simulated = Boolean.TRUE;

    @Column(name = "dataset_version", length = 128)
    private String datasetVersion;

    /** 三个输入文件的合计哈希 */
    @Column(name = "input_hash", length = 128)
    private String inputHash;

    private Long commentCount;
    private Long productCount;
    private Long categoryCount;
    private Long tagCount;

    private LocalDate startDate;
    private LocalDate endDate;

    @Column(name = "imported_at")
    private LocalDateTime importedAt;

    /** 仅成功导入后为 true */
    private Boolean completed = Boolean.FALSE;
}
