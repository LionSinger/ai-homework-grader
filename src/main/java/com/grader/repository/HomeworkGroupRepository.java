package com.grader.repository;

import com.grader.model.entity.HomeworkGroup;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public interface HomeworkGroupRepository extends JpaRepository<HomeworkGroup, Long> {

    List<HomeworkGroup> findByTaskIdOrderBySeqNoAsc(Long taskId);

    @Transactional
    void deleteByTaskId(Long taskId);

    long countByTaskId(Long taskId);

    long countByTaskIdAndStatus(Long taskId, String status);
}
