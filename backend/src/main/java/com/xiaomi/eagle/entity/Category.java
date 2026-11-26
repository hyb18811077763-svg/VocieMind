package com.xiaomi.eagle.entity;

import jakarta.persistence.*;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.AllArgsConstructor;
import java.time.LocalDateTime;



@Data
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "category")
public class Category {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 64)
    private String name;

    /** 层级 1=一级品类 2=二级 3=三级 */
    @Column(nullable = false)
    private Integer level;

    @Column(name = "parent_id")
    private Long parentId;

    @Column(length = 32)
    private String code;

}
