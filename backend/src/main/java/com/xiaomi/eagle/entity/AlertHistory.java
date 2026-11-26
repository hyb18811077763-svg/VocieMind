package com.xiaomi.eagle.entity;
import jakarta.persistence.*;
import lombok.Data;
import java.time.LocalDateTime;
@Entity @Data @Table(name="ops_alert_history")
public class AlertHistory {
 @Id @GeneratedValue(strategy=GenerationType.IDENTITY) private Long id;
 private Long alertId;
 private String previousStatus;
 private String nextStatus;
 @Column(length=64) private String operator;
 @Column(length=1000) private String note;
 private LocalDateTime createdAt=LocalDateTime.now();
}
