package com.xiaomi.eagle.repository;
import com.xiaomi.eagle.entity.CrawlBatch;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
public interface CrawlBatchRepository extends JpaRepository<CrawlBatch,Long>{List<CrawlBatch> findByTaskIdOrderByIdDesc(Long taskId);}
