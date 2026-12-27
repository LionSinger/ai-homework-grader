package com.grader.repository;

import com.grader.model.entity.ModelConfigEntity;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ModelConfigRepository extends JpaRepository<ModelConfigEntity, Long> {
}
