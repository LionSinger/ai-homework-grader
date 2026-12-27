package com.grader.repository;

import com.grader.model.entity.ExportPackage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

public interface ExportPackageRepository extends JpaRepository<ExportPackage, Long> {

    Optional<ExportPackage> findFirstByTaskIdOrderByIdDesc(Long taskId);

    @Transactional
    void deleteByTaskId(Long taskId);
}
