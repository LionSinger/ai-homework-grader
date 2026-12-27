package com.grader.repository;

import com.grader.model.entity.GradingTask;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface GradingTaskRepository extends JpaRepository<GradingTask, Long> {

    List<GradingTask> findAllByOrderByIdDesc();

    List<GradingTask> findByNameContainingOrderByIdDesc(String keyword);
}
