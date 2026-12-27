package com.grader.repository;

import com.grader.model.entity.TaskPage;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public interface TaskPageRepository extends JpaRepository<TaskPage, Long> {

    List<TaskPage> findByTaskIdAndRoleOrderByPageNoAsc(Long taskId, String role);

    List<TaskPage> findByTaskId(Long taskId);

    long countByTaskIdAndRole(Long taskId, String role);

    @Transactional
    void deleteByTaskId(Long taskId);

    @Transactional
    void deleteByTaskIdAndRole(Long taskId, String role);
}
