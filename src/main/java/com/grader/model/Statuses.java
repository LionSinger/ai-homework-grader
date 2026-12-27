package com.grader.model;

/**
 * 状态与常量定义。
 */
public final class Statuses {

    private Statuses() {
    }

    // 任务状态
    public static final String TASK_CREATED = "CREATED";
    public static final String TASK_GRADING = "GRADING";
    public static final String TASK_GRADED = "GRADED";
    public static final String TASK_PARTIAL_SUCCESS = "PARTIAL_SUCCESS";
    public static final String TASK_FAILED = "FAILED";
    /** 批改被用户终止 */
    public static final String TASK_CANCELLED = "CANCELLED";

    // 原卷分析状态
    public static final String PAPER_NONE = "NONE";
    public static final String PAPER_ANALYZING = "ANALYZING";
    public static final String PAPER_DONE = "DONE";
    public static final String PAPER_FAILED = "FAILED";
    /** 原卷分析被用户终止 */
    public static final String PAPER_CANCELLED = "CANCELLED";

    // 作业组状态
    public static final String GROUP_PENDING = "PENDING";
    public static final String GROUP_GRADING = "GRADING";
    public static final String GROUP_GRADED = "GRADED";
    public static final String GROUP_FAILED = "FAILED";
    /** 作业组批改被用户终止 */
    public static final String GROUP_CANCELLED = "CANCELLED";

    // 文件角色
    public static final String ROLE_PAPER = "PAPER";
    public static final String ROLE_ANSWER = "ANSWER";

    // 作答类型
    /** 原卷：学生在原试卷上作答（非答题卡模式） */
    public static final int ANSWER_TYPE_SAME_PAPER = 1;
    /** 答题卡：学生在答题卡上作答（答题卡模式） */
    public static final int ANSWER_TYPE_ANSWER_SHEET = 2;

    /** 是否答题卡模式（仅 2 为答题卡模式，其余按原卷/非答题卡模式处理） */
    public static boolean isAnswerSheetType(Integer answerType) {
        return Integer.valueOf(ANSWER_TYPE_ANSWER_SHEET).equals(answerType);
    }

    /** 归一化作答类型：为空或非法时按原卷（非答题卡模式）处理 */
    public static int normalizeAnswerType(Integer answerType) {
        return Integer.valueOf(ANSWER_TYPE_ANSWER_SHEET).equals(answerType)
                ? ANSWER_TYPE_ANSWER_SHEET : ANSWER_TYPE_SAME_PAPER;
    }

    // 文件类型
    public static final String FILE_IMAGE = "IMAGE";
    public static final String FILE_ZIP = "ZIP";
    public static final String FILE_PDF = "PDF";

    // 判定结论
    public static final String VERDICT_CORRECT = "正确";
    public static final String VERDICT_PARTIAL = "部分正确";
    public static final String VERDICT_WRONG = "错误";
    public static final String VERDICT_UNANSWERED = "未作答";

    // 导出包状态
    public static final String EXPORT_GENERATING = "GENERATING";
    public static final String EXPORT_DONE = "DONE";
    public static final String EXPORT_FAILED = "FAILED";
}
