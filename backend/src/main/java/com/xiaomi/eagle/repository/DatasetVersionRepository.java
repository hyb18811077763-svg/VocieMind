package com.xiaomi.eagle.repository;

import com.xiaomi.eagle.entity.DatasetVersion;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

/** 数据集版本查询。 */
public interface DatasetVersionRepository extends JpaRepository<DatasetVersion, Long> {

    Optional<DatasetVersion> findFirstByCompletedTrueOrderByIdDesc();

    Optional<DatasetVersion> findFirstByInputHash(String inputHash);
}
