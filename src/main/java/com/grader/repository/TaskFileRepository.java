package com.grader.repository;

import com.grader.model.entity.TaskFile;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public interface TaskFileRepository extends JpaRepository<TaskFile, Long> {

    List<TaskFile> findByTaskIdAndRoleOrderByIdAsc(Long taskId, String role);

    List<TaskFile> findByTaskId(Long taskId);

    @Transactional
    void deleteByTaskId(Long taskId);

    @Transactional
    void deleteByTaskIdAndRole(Long taskId, String role);
}
