package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.entity.CrawlSchedule;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface CrawlScheduleRepository extends JpaRepository<CrawlSchedule, Long> {

    List<CrawlSchedule> findAllByOrderByIdDesc();

    List<CrawlSchedule> findByEnabledTrue();
}
