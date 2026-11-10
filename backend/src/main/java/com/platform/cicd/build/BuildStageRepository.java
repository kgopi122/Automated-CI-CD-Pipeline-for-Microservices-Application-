package com.platform.cicd.build;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface BuildStageRepository extends JpaRepository<BuildStage, Long> {

    List<BuildStage> findByBuildIdOrderByStageOrderAsc(Long buildId);

    List<BuildStage> findByBuildIdAndBuildUserIdOrderByStageOrderAsc(Long buildId, Long userId);

    Optional<BuildStage> findByBuildIdAndStageOrder(Long buildId, Integer stageOrder);

    Optional<BuildStage> findByBuildIdAndBuildUserIdAndStageOrder(Long buildId, Long userId, Integer stageOrder);
}

