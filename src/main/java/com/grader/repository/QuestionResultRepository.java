package com.grader.repository;

import com.grader.model.entity.QuestionResult;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

public interface QuestionResultRepository extends JpaRepository<QuestionResult, Long> {

    List<QuestionResult> findByGroupIdOrderBySeqNoAsc(Long groupId);

    List<QuestionResult> findByGroupIdIn(List<Long> groupIds);

    @Transactional
    void deleteByGroupId(Long groupId);

    @Transactional
    void deleteByTaskId(Long taskId);
}
