package com.grader.service;

import com.alibaba.fastjson2.JSON;
import com.grader.common.BizException;
import com.grader.grading.AnnotationService;
import com.grader.grading.GradingResultParser;
import com.grader.grading.GradingService;
import com.grader.model.Statuses;
import com.grader.model.dto.ReviewRequest;
import com.grader.model.entity.HomeworkGroup;
import com.grader.model.entity.QuestionResult;
import com.grader.model.entity.TaskPage;
import com.grader.repository.HomeworkGroupRepository;
import com.grader.repository.QuestionResultRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 人工复核：修改答案/判定/得分/错因后，重新汇总并重绘标注图。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReviewService {

    private final GradingService gradingService;
    private final HomeworkGroupRepository groupRepository;
    private final QuestionResultRepository questionResultRepository;
    private final AnnotationService annotationService;

    @Transactional
    public Map<String, Object> review(Long groupId, ReviewRequest request) {
        HomeworkGroup group = gradingService.requireGroup(groupId);
        if (Statuses.GROUP_GRADING.equals(group.getStatus())) {
            throw new BizException("该作业正在批改中，暂不能修改");
        }
        List<QuestionResult> questions = questionResultRepository.findByGroupIdOrderBySeqNoAsc(groupId);
        if (questions.isEmpty()) {
            throw new BizException("该作业暂无批改结果，无法修改");
        }
        if (request == null || request.getQuestions() == null || request.getQuestions().isEmpty()) {
            throw new BizException("缺少需要修改的题目");
        }
        Map<Long, QuestionResult> byId = new LinkedHashMap<>();
        for (QuestionResult q : questions) {
            byId.put(q.getId(), q);
        }
        for (ReviewRequest.ReviewItem item : request.getQuestions()) {
            if (item == null || item.getId() == null) {
                throw new BizException("修改项缺少题目 id");
            }
            QuestionResult q = byId.get(item.getId());
            if (q == null) {
                throw new BizException("题目不属于该作业：" + item.getId());
            }
            if (item.getStudentAnswer() != null) {
                q.setStudentAnswer(item.getStudentAnswer());
            }
            if (item.getVerdict() != null) {
                String verdict = GradingResultParser.normalizeVerdict(item.getVerdict(), q.getStudentAnswer());
                if (!isValidVerdict(item.getVerdict())) {
                    throw new BizException("判定只能填写：正确、部分正确、错误、未作答");
                }
                q.setVerdict(verdict);
                q.setIsCorrect(GradingResultParser.toIsCorrect(verdict));
            }
            if (item.getAnswerScore() != null) {
                if (item.getAnswerScore() < 0) {
                    throw new BizException("得分不能为负数");
                }
                q.setAnswerScore(item.getAnswerScore());
            }
            if (item.getErrorAnalysis() != null) {
                q.setErrorAnalysis(item.getErrorAnalysis());
            }
            if (item.getAnswerAnalysis() != null) {
                q.setAnswerAnalysis(item.getAnswerAnalysis());
            }
            if (item.getStandardAnswer() != null) {
                q.setStandardAnswer(item.getStandardAnswer());
            }
            q.setEdited(true);
        }
        questionResultRepository.saveAll(questions);

        gradingService.recomputeSummary(group, questions);
        try {
            List<TaskPage> groupPages = gradingService.groupPages(group);
            List<String> annotated = annotationService.annotate(group.getTaskId(), group.getSeqNo(),
                    groupPages, questions);
            group.setAnnotatedImages(JSON.toJSONString(annotated));
        } catch (Exception e) {
            log.warn("[人工复核] 重绘标注图失败：groupId={}, 原因={}", groupId, e.getMessage());
        }
        groupRepository.save(group);
        log.info("[人工复核] groupId={}, 修改题目数={}", groupId, request.getQuestions().size());
        return gradingService.groupDetail(groupId);
    }

    private static boolean isValidVerdict(String raw) {
        String v = StringUtils.trimToEmpty(raw);
        return Statuses.VERDICT_CORRECT.equals(v) || Statuses.VERDICT_PARTIAL.equals(v)
                || Statuses.VERDICT_WRONG.equals(v) || Statuses.VERDICT_UNANSWERED.equals(v);
    }
}
