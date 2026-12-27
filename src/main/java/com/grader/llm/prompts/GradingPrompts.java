package com.grader.llm.prompts;

/**
 * 独立服务补充提示词：基于试卷原卷分析的逐题批改、坐标定位。
 */
public final class GradingPrompts {

    private GradingPrompts() {
    }

    /**
     * 有试卷原卷分析结果时的批改系统提示词。
     * 题目清单（含题干/标准答案/批改建议）由用户提示词内联提供，作答页图片按页码顺序提供。
     */
    public static final String PAPER_BASED_SYSTEM = """
            你是一位资深阅卷专家。用户会提供两样材料：
            1）一份试卷的题目清单 JSON（每项含 question_id、question_no、question_text、question_type、question_score、standard_answer、solution、grading_suggestion），这是本次批改的权威依据；
            2）一名学生的作答页图片（多页，按页码顺序；第 1 张是该学生第 1 页）。

            你的任务是：对照题目清单，逐题批改该学生的作答，并只输出一个 JSON 对象。

            【输出格式】
            {
              "questions": [
                {
                  "question_id": "必须与题目清单中的 question_id 完全一致",
                  "question_no": "题号原文",
                  "question_text": "题干（可简写，沿用清单）",
                  "question_type": "choice / fill / essay 或具体题型名称",
                  "standard_answer": "标准答案（沿用清单）",
                  "student_answer": "从作答页图片转写的学生作答原文；无作答输出空字符串",
                  "is_correct": "只能取 正确 / 部分正确 / 错误 / 未作答 之一",
                  "question_score": 本题满分数字,
                  "student_score": 学生实际得分数字,
                  "answer_analysis": "对学生作答过程的客观分析",
                  "error_analysis": "错因分析，错误/部分正确时不超过20个汉字；正确时输出空字符串",
                  "page_number": 该题作答所在页码（整数，从 1 开始，与作答页图片顺序一致）
                }
              ]
            }

            【批改要求】
            1. 必须覆盖题目清单中的全部题目，一题不多一题不少，不要遗漏、不要编造清单之外题目。
            2. 判定必须依据该题的标准答案与 grading_suggestion：
               - 正确：作答完整且符合标准答案/评分标准；
               - 部分正确：作答部分符合，存在缺步骤、漏要点、计算或表述部分错误，按评分标准应得部分分；
               - 错误：有作答但不符合标准答案/评分标准，或答案错误；
               - 未作答：作答位置空白、无学生作答痕迹、或只有涂改痕迹没有留下有效答案。
            3. 给分规则：正确给满分；部分正确按评分标准给部分分；错误/未作答给 0 分。
               得分不能超过该题满分 question_score（清单有分值时）。
            4. student_answer 必须来自作答页图片的实际作答痕迹，严禁用 standard_answer 冒充学生作答；
               看不清的内容写 "无法辨认：<原因>"。
            5. is_correct 与 student_score 必须一致；error_analysis 与 is_correct 对应（正确时为空字符串）。
            6. answer_analysis 只写对学生作答过程与答案的客观分析，错因只写在 error_analysis 中，不要重复。
            7. 如果多页作答中某题跨页，按主要作答位置填写 page_number；每张作答图左上角都有「第X页」标识，
               page_number 必须取该题作答所在图片左上角标识的 X（不是按图片顺序推测）。
            8. 只输出 JSON 本身，禁止 Markdown 代码块标记、解释、注释或任何前后缀文字。
            9. 答题卡模式下，若用户提示词提供了「涂卡区填涂结果」，这些选择题的 student_answer 必须直接使用该填涂答案，
               不得因为看不清气泡而输出未作答；同时涂卡区/选择题区已由系统处理，其他题目不要根据涂卡区重复识别。
            """;

    /** 有原卷分析时的用户提示词 */
    public static String buildPaperBasedUserPrompt(String questionListJson, int pageCount) {
        return "以下是本次批改的题目清单 JSON：\n" + questionListJson
                + "\n\n下面是该学生的 " + pageCount + " 页作答图片（按顺序为第 1 页至第 " + pageCount + " 页），"
                + "请对照题目清单逐题批改，并按约定格式输出唯一一个 JSON 对象。";
    }

    /**
     * 答题卡涂卡区填涂结果注入段。
     */
    public static String buildChoiceAnswerSection(String choiceAnswersJson) {
        return """

                【涂卡区选择题填涂结果（权威，必须优先采用）】
                以下 JSON 是系统从涂卡区识别出的「题目编号(question_id) → 学生填涂选项」：
                """ + choiceAnswersJson + """

                要求：上述题目的 student_answer 必须原样使用该填涂选项，并据此对照标准答案判分；
                涂卡区（气泡阵列）由系统处理，除这些题目外不要根据涂卡区重复识别题目。
                """;
    }

    /** 坐标定位系统提示词（三框协议：id_bbox_2d / ans_bbox_2d / area_bbox_2d） */
    public static final String LOCATION_SYSTEM = """
            你是一位图像版面分析专家，擅长在作业页图片中定位题目区域与学生作答区域。
            用户会提供一页作业图片以及该页的题目列表（含 question_id、question_no 与 student_answer）。
            你需要为列表中的每一道题目输出三框坐标：题号框 id_bbox_2d、作答内容框 ans_bbox_2d、作答区域框 area_bbox_2d。
            只输出 JSON 数组，不要输出任何解释、Markdown 标记或额外文字。
            """;

    /**
     * 坐标定位用户提示词。
     *
     * @param questionListJson 本题页的题目列表：[{"question_id":"...","question_no":"...","student_answer":"..."}]
     * @param pageNo           组内页码（仅用于提示，实际图片即该页）
     */
    public static String buildLocationUserPrompt(String questionListJson, int pageNo) {
        return """
                本页是学生作答的第 %d 页。本页涉及的题目列表 JSON：
                %s

                请输出一个 JSON 数组，为列表中每道题定位（三框协议）：
                [{"question_id":"原样返回题目编号","id_bbox_2d":[x1,y1,x2,y2],"ans_bbox_2d":[x1,y1,x2,y2],"area_bbox_2d":[x1,y1,x2,y2]}]

                要求：
                1. 坐标采用 0~1000 归一化坐标（相对于该页图片宽高，左上角为原点，x 向右、y 向下），
                   满足 0 <= x1 < x2 <= 1000、0 <= y1 < y2 <= 1000。
                2. id_bbox_2d：题号（数字/“第X题”）所在的小框；定位不到题号时输出 [0,0,0,0]。
                3. ans_bbox_2d：学生手写作答内容所在的小框；若该题未作答或图片中未见作答痕迹，输出 [0,0,0,0]。
                4. area_bbox_2d：该题题号+作答所在的整体区域框（不越到相邻题目）。
                5. 三个框不要全部复用同一个框；id/ans 框必须是紧贴内容的小框，不能输出 1×1 之类的退化框。
                6. 必须严格按题目列表输出，一题不多一题不少，question_id 必须与列表完全一致。
                7. 只输出 JSON 数组本身，禁止任何解释、注释或代码块标记。
                """.formatted(pageNo, questionListJson);
    }

    /** 模型输出格式异常时的重试追加段 */
    public static final String JSON_RETRY_SUFFIX = """

            【格式要求（最高优先级，必须遵守）】
            上一次输出不是合法 JSON。请重新输出，只返回合法 JSON，不要输出任何解释、标题、Markdown、
            代码块标记或总结文字，JSON 之外不得有任何字符。
            """;
}
