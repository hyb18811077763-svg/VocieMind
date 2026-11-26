package com.xiaomi.eagle.repository;
import com.xiaomi.eagle.entity.RawCapture;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
public interface RawCaptureRepository extends JpaRepository<RawCapture,Long>{
 List<RawCapture> findByBatchNoOrderByIdAsc(String batchNo);
 long countByBatchNo(String batchNo);
}
