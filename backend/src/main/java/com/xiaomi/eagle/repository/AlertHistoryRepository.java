package com.xiaomi.eagle.repository;
import com.xiaomi.eagle.entity.AlertHistory;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
public interface AlertHistoryRepository extends JpaRepository<AlertHistory,Long>{List<AlertHistory> findByAlertIdOrderByIdAsc(Long alertId);}
