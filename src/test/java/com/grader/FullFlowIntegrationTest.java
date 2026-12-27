package com.grader;

import com.grader.llm.ChatResult;
import com.grader.llm.ModelClient;
import com.grader.llm.prompts.GradingPrompts;
import com.grader.llm.prompts.PaperPrompts;
import com.grader.orientation.OrientationClassifier;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 全链路集成测试：Mock 大模型调用，验证 创建任务 → 原卷分析 → 上传答卷 → 分组批改（含定位/标注）
 * → 人工复核 → 导出 zip → 下载 的完整流程，以及 zip/PDF 拆页与模型配置接口。
 */
@SpringBootTest
@AutoConfigureMockMvc
class FullFlowIntegrationTest {

    private static final String TREE_JSON = """
            {"paper":{"title":"测试试卷","subject":"数学","grade":"高一","totalScore":"20","pageCount":1},
             "tree":[{"id":"一","nodeType":"section","questionNo":"","title":"一、填空题","stem":"","pageNo":1,"score":null,
               "children":[
                 {"id":"1-1","nodeType":"question","questionNo":"1","title":"","stem":"1+1=?","pageNo":1,"score":"10","customQuestionType":"fill","children":[]},
                 {"id":"1-2","nodeType":"question","questionNo":"2","title":"","stem":"2+2=?","pageNo":1,"score":"10","customQuestionType":"fill","children":[]}
               ]}]}
            """;

    private static final String ANSWERS_JSON = """
            {"answers":[
              {"leafId":"1-1","questionNo":"1","answerType":"填空题","standardAnswer":"2","solution":"1+1=2","gradingSuggestion":"答案唯一。本题 10 分。","confidence":"high"},
              {"leafId":"1-2","questionNo":"2","answerType":"填空题","standardAnswer":"4","solution":"2+2=4","gradingSuggestion":"答案唯一。本题 10 分。","confidence":"high"}
            ]}
            """;

    private static final String GRADING_JSON = """
            {"questions":[
              {"question_id":"1","question_no":"1","question_text":"1+1=?","question_type":"fill",
               "standard_answer":"2","student_answer":"2","is_correct":"正确","question_score":10,"student_score":10,
               "answer_analysis":"作答正确","error_analysis":"","page_number":1},
              {"question_id":"2","question_no":"2","question_text":"2+2=?","question_type":"fill",
               "standard_answer":"4","student_answer":"5","is_correct":"错误","question_score":10,"student_score":0,
               "answer_analysis":"作答错误","error_analysis":"计算失误","page_number":1}
            ]}
            """;

    private static final String LOCATION_JSON = """
            [{"question_id":"1","q_bbox":[100,100,500,300],"a_bbox":[120,320,480,500]},
             {"question_id":"2","q_bbox":[100,520,500,700],"a_bbox":[120,720,480,900]}]
            """;

    private static final String SINGLE_PASS_JSON = """
            {"id":"paper","nodeType":"paper","title":"数学练习","subject":"数学",
             "children":[
               {"id":"一","nodeType":"section","title":"一、填空题","stem":"","children":[
                 {"id":"一-1","nodeType":"question","questionNo":"1","stem":"1+1=?","pageNo":1,"score":"5",
                  "questionType":{"category":"fill","label":"填空题"},"standardAnswer":"2","solution":"1+1=2",
                  "gradingSuggestion":"答案唯一。本题 5 分。","studentAnswer":"2","isCorrect":"正确","studentScore":"5",
                  "errorReason":"","children":[]},
                 {"id":"一-2","nodeType":"question","questionNo":"2","stem":"2+2=?","pageNo":2,"score":"5",
                  "questionType":{"category":"fill","label":"填空题"},"standardAnswer":"4","solution":"2+2=4",
                  "gradingSuggestion":"答案唯一。本题 5 分。","studentAnswer":"3","isCorrect":"错误","studentScore":"0",
                  "errorReason":"计算失误","children":[]}
               ]}
             ]}
            """;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws IOException {
        Path tempDir = Files.createTempDirectory("grader-it-");
        registry.add("grader.data-dir", () -> tempDir.toString());
        registry.add("grader.grading.concurrency", () -> "2");
        registry.add("grader.grading.max-attempts", () -> "1");
        registry.add("grader.grading.retry-backoff-ms", () -> "10");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private ModelClient modelClient;

    @MockBean
    private OrientationClassifier orientationClassifier;

    @BeforeEach
    void stubModel() {
        // 默认所有页面方向正确（doc_ori label=0，无需旋转）；特殊场景在用例内覆盖
        when(orientationClassifier.classify(any(byte[].class)))
                .thenReturn(new OrientationClassifier.Result(0, 0.95));
        when(modelClient.chat(anyString(), anyString(), anyList())).thenAnswer(invocation -> {
            String system = invocation.getArgument(0);
            if (PaperPrompts.TREE_SYSTEM.equals(system)) {
                return chatResult(TREE_JSON);
            }
            if (PaperPrompts.ANSWER_SYSTEM.equals(system)) {
                return chatResult(ANSWERS_JSON);
            }
            if (GradingPrompts.PAPER_BASED_SYSTEM.equals(system)) {
                return chatResult(GRADING_JSON);
            }
            if (PaperPrompts.SINGLE_PASS_SYSTEM.equals(system)) {
                return chatResult(SINGLE_PASS_JSON);
            }
            throw new IllegalStateException("未预期的系统提示词调用");
        });
        when(modelClient.chat(nullable(String.class), anyString(), anyString(), anyList())).thenAnswer(invocation -> {
            String system = invocation.getArgument(1);
            String userPrompt = invocation.getArgument(2);
            if (GradingPrompts.LOCATION_SYSTEM.equals(system)) {
                return chatResult(LOCATION_JSON);
            }
            // 答题卡版面检测：测试用白板图片无涂卡区，返回空版面使其走通用定位
            if (com.grader.answercard.PromptResources.ANSWER_CARD_DETECT.equals(userPrompt)) {
                return chatResult("{\"hasCard\":false,\"choiceRegions\":[],\"blankRegions\":[]}");
            }
            throw new IllegalStateException("未预期的系统提示词调用（定位）");
        });
    }

    @Test
    void shouldRunFullFlowWithPaperAnalysisReviewAndExport() throws Exception {
        long taskId = createTask("集成测试任务", 1);

        // 1. 上传原卷并等待异步分析完成
        MvcResult uploadPaper = mockMvc.perform(multipart("/api/tasks/" + taskId + "/paper")
                        .file(file("paper.png", pngBytes("试卷原卷")))
                        .file(file("paper2.png", pngBytes("试卷原卷2"))))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(json(uploadPaper).path("code").asInt()).isEqualTo(0);

        JsonNode paperStatus = awaitGet("/api/tasks/" + taskId + "/paper",
                node -> "DONE".equals(node.path("paperStatus").asText())
                        || "FAILED".equals(node.path("paperStatus").asText()), 15000);
        assertThat(paperStatus.path("paperStatus").asText()).isEqualTo("DONE");
        assertThat(paperStatus.path("meta").path("leafCount").asInt()).isEqualTo(2);
        assertThat(paperStatus.path("questions")).hasSize(2);

        // 2. 上传两份答卷（每份 1 页 → 两个作业组）；选择「答题卡」走答题卡模式（基于原卷题目清单批改）
        MvcResult uploadAnswers = mockMvc.perform(multipart("/api/tasks/" + taskId + "/answers")
                        .file(file("answer1.png", pngBytes("学生1")))
                        .file(file("answer2.png", pngBytes("学生2")))
                        .param("answerType", "2"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(json(uploadAnswers).path("data").path("answerPageCount").asInt()).isEqualTo(2);

        // 3. 开始批改并等待完成
        mockMvc.perform(post("/api/tasks/" + taskId + "/start"))
                .andExpect(status().isOk());
        JsonNode taskDetail = awaitGet("/api/tasks/" + taskId,
                node -> "GRADED".equals(node.path("status").asText())
                        || "PARTIAL_SUCCESS".equals(node.path("status").asText())
                        || "FAILED".equals(node.path("status").asText()), 20000);
        assertThat(taskDetail.path("status").asText()).isEqualTo("GRADED");
        JsonNode groups = taskDetail.path("groups");
        assertThat(groups).hasSize(2);
        JsonNode firstGroup = groups.get(0);
        assertThat(firstGroup.path("status").asText()).isEqualTo("GRADED");
        assertThat(firstGroup.path("totalScore").asDouble()).isEqualTo(10.0);
        assertThat(firstGroup.path("maxScore").asDouble()).isEqualTo(20.0);
        assertThat(firstGroup.path("correctCount").asInt()).isEqualTo(1);
        assertThat(firstGroup.path("wrongCount").asInt()).isEqualTo(1);

        long groupId = firstGroup.path("id").asLong();
        JsonNode groupDetail = awaitGet("/api/groups/" + groupId,
                node -> node.path("questions").size() == 2, 5000);
        JsonNode pages = groupDetail.path("pages");
        assertThat(pages).hasSize(1);
        assertThat(pages.get(0).path("annotatedUrl").asText()).isNotBlank();
        JsonNode questions = groupDetail.path("questions");
        assertThat(questions).hasSize(2);
        assertThat(questions.get(0).path("qBbox").asText()).isEqualTo("[100,100,500,300]");
        assertThat(questions.get(1).path("aBbox").asText()).isEqualTo("[120,720,480,900]");
        assertThat(questions.get(1).path("errorAnalysis").asText()).isEqualTo("计算失误");

        // 标注图可访问
        String annotatedUrl = pages.get(0).path("annotatedUrl").asText();
        mockMvc.perform(get(annotatedUrl)).andExpect(status().isOk());

        // 4. 人工复核：把第 2 题改为正确并给满分
        long secondQuestionId = questions.get(1).path("id").asLong();
        String reviewBody = """
                {"questions":[{"id":%d,"verdict":"正确","answerScore":10,"errorAnalysis":"","studentAnswer":"4"}]}
                """.formatted(secondQuestionId);
        MvcResult reviewResult = mockMvc.perform(post("/api/groups/" + groupId + "/review")
                        .contentType("application/json")
                        .content(reviewBody))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode reviewed = json(reviewResult).path("data");
        assertThat(reviewed.path("group").path("correctCount").asInt()).isEqualTo(2);
        assertThat(reviewed.path("group").path("wrongCount").asInt()).isEqualTo(0);
        assertThat(reviewed.path("group").path("totalScore").asDouble()).isEqualTo(20.0);
        JsonNode reviewedQ2 = reviewed.path("questions").get(1);
        assertThat(reviewedQ2.path("verdict").asText()).isEqualTo("正确");
        assertThat(reviewedQ2.path("edited").asBoolean()).isTrue();
        assertThat(reviewedQ2.path("answerScore").asDouble()).isEqualTo(10.0);

        // 5. 导出并下载 zip，校验目录结构与内容
        MvcResult exportResult = mockMvc.perform(post("/api/tasks/" + taskId + "/export"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode exportData = json(exportResult).path("data");
        assertThat(exportData.path("status").asText()).isEqualTo("DONE");
        assertThat(exportData.path("fileName").asText()).endsWith(".zip");

        MvcResult download = mockMvc.perform(get("/api/tasks/" + taskId + "/export/download"))
                .andExpect(status().isOk())
                .andReturn();
        byte[] zipBytes = download.getResponse().getContentAsByteArray();
        List<String> entryNames = readZipEntryNames(zipBytes);
        assertThat(entryNames).contains(
                "作业1/原图/第1页.jpg",
                "作业1/标注图/第1页_标注.jpg",
                "作业1/批改明细.json",
                "作业1/批改明细.xlsx",
                "作业2/原图/第1页.jpg",
                "作业2/标注图/第1页_标注.jpg",
                "作业2/批改明细.json",
                "作业2/批改明细.xlsx");
        // 校验 JSON 明细内容
        String detailJson = readZipEntryContent(zipBytes, "作业1/批改明细.json");
        JsonNode detailNode = objectMapper.readTree(detailJson);
        assertThat(detailNode.path("questions")).hasSize(2);
        assertThat(detailNode.path("questions").get(1).path("verdict").asText()).isEqualTo("正确");
    }

    @Test
    void shouldGradeWithoutPaperUsingSinglePass() throws Exception {
        long taskId = createTask("无原卷任务", 2);
        mockMvc.perform(multipart("/api/tasks/" + taskId + "/answers")
                        .file(file("a1.png", pngBytes("答卷1")))
                        .file(file("a2.png", pngBytes("答卷2"))))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/tasks/" + taskId + "/start"))
                .andExpect(status().isOk());
        JsonNode detail = awaitGet("/api/tasks/" + taskId,
                node -> "GRADED".equals(node.path("status").asText())
                        || "FAILED".equals(node.path("status").asText()), 20000);
        assertThat(detail.path("status").asText()).isEqualTo("GRADED");
        assertThat(detail.path("groups")).hasSize(1);
        long groupId = detail.path("groups").get(0).path("id").asLong();
        JsonNode group = awaitGet("/api/groups/" + groupId,
                node -> node.path("questions").size() == 2, 5000);
        JsonNode questions = group.path("questions");
        assertThat(questions.get(0).path("verdict").asText()).isEqualTo("正确");
        assertThat(questions.get(1).path("verdict").asText()).isEqualTo("错误");
        assertThat(questions.get(1).path("answerScore").asDouble()).isEqualTo(0.0);
    }

    @Test
    void shouldUseSinglePassForSamePaperModeEvenWithPaper() throws Exception {
        long taskId = createTask("原卷模式批改", 1);
        // 先上传并完成原卷分析，验证非答题卡模式不会使用原卷题目清单
        mockMvc.perform(multipart("/api/tasks/" + taskId + "/paper")
                        .file(file("paper.png", pngBytes("试卷原卷"))))
                .andExpect(status().isOk());
        JsonNode paperStatus = awaitGet("/api/tasks/" + taskId + "/paper",
                node -> "DONE".equals(node.path("paperStatus").asText())
                        || "FAILED".equals(node.path("paperStatus").asText()), 15000);
        assertThat(paperStatus.path("paperStatus").asText()).isEqualTo("DONE");

        mockMvc.perform(multipart("/api/tasks/" + taskId + "/answers")
                        .file(file("answer1.png", pngBytes("学生作答")))
                        .param("answerType", "1"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/tasks/" + taskId + "/start"))
                .andExpect(status().isOk());
        JsonNode detail = awaitGet("/api/tasks/" + taskId,
                node -> "GRADED".equals(node.path("status").asText())
                        || "FAILED".equals(node.path("status").asText()), 20000);
        assertThat(detail.path("status").asText()).isEqualTo("GRADED");
        assertThat(detail.path("answerType").asInt()).isEqualTo(1);
        assertThat(detail.path("groups")).hasSize(1);
        // SINGLE_PASS_JSON 结果：满分 10、得分 5，说明走的是单轮合并分析（非原卷题目清单 10/20）
        JsonNode group = detail.path("groups").get(0);
        assertThat(group.path("totalScore").asDouble()).isEqualTo(5.0);
        assertThat(group.path("maxScore").asDouble()).isEqualTo(10.0);
    }

    @Test
    void shouldRejectAnswerSheetModeWithoutPaperAnalysis() throws Exception {
        long taskId = createTask("答题卡模式无原卷", 1);
        mockMvc.perform(multipart("/api/tasks/" + taskId + "/answers")
                        .file(file("answer1.png", pngBytes("学生作答")))
                        .param("answerType", "2"))
                .andExpect(status().isOk());

        MvcResult start = mockMvc.perform(post("/api/tasks/" + taskId + "/start"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode startBody = json(start);
        assertThat(startBody.path("code").asInt()).isNotEqualTo(0);
        assertThat(startBody.path("message").asText()).contains("答题卡模式");

        MvcResult detailResult = mockMvc.perform(get("/api/tasks/" + taskId))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode detail = json(detailResult).path("data");
        assertThat(detail.path("answerType").asInt()).isEqualTo(2);
        assertThat(detail.path("status").asText()).isEqualTo("CREATED");
        assertThat(detail.path("groups")).isEmpty();
    }

    @Test
    void shouldCancelPaperAnalysis() throws Exception {
        long taskId = createTask("终止试卷分析", 1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            String system = invocation.getArgument(0);
            if (PaperPrompts.TREE_SYSTEM.equals(system)) {
                entered.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new RuntimeException("interrupted");
                }
                return chatResult(TREE_JSON);
            }
            if (PaperPrompts.ANSWER_SYSTEM.equals(system)) {
                return chatResult(ANSWERS_JSON);
            }
            throw new IllegalStateException("未预期的系统提示词调用");
        }).when(modelClient).chat(anyString(), anyString(), anyList());
        try {
            mockMvc.perform(multipart("/api/tasks/" + taskId + "/paper")
                            .file(file("paper.png", pngBytes("试卷原卷"))))
                    .andExpect(status().isOk());
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            mockMvc.perform(post("/api/tasks/" + taskId + "/paper/cancel"))
                    .andExpect(status().isOk());
            JsonNode paper = awaitGet("/api/tasks/" + taskId + "/paper",
                    node -> "CANCELLED".equals(node.path("paperStatus").asText()), 5000);
            assertThat(paper.path("paperStatus").asText()).isEqualTo("CANCELLED");
        } finally {
            release.countDown();
        }
    }

    @Test
    void shouldCancelGrading() throws Exception {
        long taskId = createTask("终止批改", 1);
        mockMvc.perform(multipart("/api/tasks/" + taskId + "/answers")
                        .file(file("answer1.png", pngBytes("学生作答"))))
                .andExpect(status().isOk());
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            String system = invocation.getArgument(0);
            if (PaperPrompts.SINGLE_PASS_SYSTEM.equals(system)) {
                entered.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new RuntimeException("interrupted");
                }
                return chatResult(SINGLE_PASS_JSON);
            }
            throw new IllegalStateException("未预期的系统提示词调用");
        }).when(modelClient).chat(anyString(), anyString(), anyList());
        try {
            mockMvc.perform(post("/api/tasks/" + taskId + "/start"))
                    .andExpect(status().isOk());
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            mockMvc.perform(post("/api/tasks/" + taskId + "/grading/cancel"))
                    .andExpect(status().isOk());
            JsonNode detail = awaitGet("/api/tasks/" + taskId,
                    node -> "CANCELLED".equals(node.path("status").asText()), 5000);
            assertThat(detail.path("status").asText()).isEqualTo("CANCELLED");
            assertThat(detail.path("groups").get(0).path("status").asText()).isEqualTo("CANCELLED");
        } finally {
            release.countDown();
        }
    }

    @Test
    void shouldCorrectZipOrientationByPredictionAndPattern() throws Exception {
        // 4 页均为「图片已顺时针旋转 270°」（需顺时针回正 90°）；第 3 页模型误判为 0°：
        // 规律共识应把偏离页修正为 90° 回正旋转，4 页全部旋转（400x600 → 600x400）
        int[] predictedLabels = {270, 270, 0, 270};
        AtomicInteger callIndex = new AtomicInteger();
        doAnswer(invocation -> {
            int index = callIndex.getAndIncrement();
            int label = predictedLabels[Math.min(index, predictedLabels.length - 1)];
            return new OrientationClassifier.Result(label, 0.95);
        }).when(orientationClassifier).classify(any(byte[].class));

        long taskId = createTask("zip方向纠正", 2);
        byte[] zipBytes = zipBytes(List.of("p1.png", "p2.png", "p3.png", "p4.png"),
                List.of(pngBytes("页1"), pngBytes("页2"), pngBytes("页3"), pngBytes("页4")));
        mockMvc.perform(multipart("/api/tasks/" + taskId + "/answers")
                        .file(new MockMultipartFile("files", "answers.zip", "application/zip", zipBytes))
                        .param("answerType", "1"))
                .andExpect(status().isOk());

        MvcResult pagesResult = mockMvc.perform(get("/api/tasks/" + taskId + "/pages"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode pages = json(pagesResult).path("data");
        assertThat(pages).hasSize(4);
        // 原图 400x600，顺时针旋转 90° 后宽高互换为 600x400
        for (JsonNode page : pages) {
            assertThat(page.path("width").asInt()).isEqualTo(600);
            assertThat(page.path("height").asInt()).isEqualTo(400);
        }
    }

    @Test
    void shouldIngestZipNaturalOrderAndPdfPages() throws Exception {
        long taskId = createTask("拆页测试", 2);

        // zip 包：文件名自然排序 page1 < page2 < page10，且忽略 __MACOSX
        byte[] zipBytes = zipBytes(List.of(
                "sub/page10.png", "sub/page2.png", "sub/page1.png", "__MACOSX/._page1.png"),
                List.of(pngBytes("10"), pngBytes("2"), pngBytes("1"), pngBytes("ignore")));
        mockMvc.perform(multipart("/api/tasks/" + taskId + "/answers")
                        .file(new MockMultipartFile("files", "answers.zip", "application/zip", zipBytes)))
                .andExpect(status().isOk());
        MvcResult pagesResult = mockMvc.perform(get("/api/tasks/" + taskId + "/pages"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode pages = json(pagesResult).path("data");
        assertThat(pages).hasSize(3);
        assertThat(pages.get(0).path("originalName").asText()).contains("page1");
        assertThat(pages.get(1).path("originalName").asText()).contains("page2");
        assertThat(pages.get(2).path("originalName").asText()).contains("page10");

        // 追加 2 页 PDF
        byte[] pdfBytes = twoPagePdf();
        MvcResult appendResult = mockMvc.perform(multipart("/api/tasks/" + taskId + "/answers")
                        .file(new MockMultipartFile("files", "scan.pdf", "application/pdf", pdfBytes))
                        .param("append", "true"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(json(appendResult).path("data").path("answerPageCount").asInt()).isEqualTo(5);
    }

    @Test
    void shouldReadAndSaveModelSettings() throws Exception {
        MvcResult initial = mockMvc.perform(get("/api/settings/model"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(json(initial).path("code").asInt()).isEqualTo(0);

        String body = """
                {"protocol":"OPENAI","baseUrl":"https://dashscope.aliyuncs.com/compatible-mode/v1",
                 "apiKey":"test-secret-key-123456","model":"qwen3-vl-plus","locationModel":"qwen3-vl-plus",
                 "temperature":0.2,"maxTokens":4096,"thinking":false,
                 "inputPricePerMillion":2.0,"outputPricePerMillion":8.0}
                """;
        MvcResult saved = mockMvc.perform(post("/api/settings/model")
                        .contentType("application/json").content(body))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = json(saved).path("data");
        assertThat(data.path("protocol").asText()).isEqualTo("OPENAI");
        assertThat(data.path("hasApiKey").asBoolean()).isTrue();
        assertThat(data.path("apiKeyMasked").asText()).doesNotContain("test-secret-key-123456");
        assertThat(data.path("model").asText()).isEqualTo("qwen3-vl-plus");
        assertThat(data.path("inputPricePerMillion").asDouble()).isEqualTo(2.0);
        assertThat(data.path("outputPricePerMillion").asDouble()).isEqualTo(8.0);

        // 再次保存且 apiKey 留空：保持原 key
        String body2 = """
                {"protocol":"DASHSCOPE","baseUrl":"https://dashscope.aliyuncs.com/api/v1",
                 "model":"qwen3-vl-plus"}
                """;
        MvcResult saved2 = mockMvc.perform(post("/api/settings/model")
                        .contentType("application/json").content(body2))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data2 = json(saved2).path("data");
        assertThat(data2.path("protocol").asText()).isEqualTo("DASHSCOPE");
        assertThat(data2.path("hasApiKey").asBoolean()).isTrue();
        // 未提交单价字段时保留原配置
        assertThat(data2.path("inputPricePerMillion").asDouble()).isEqualTo(2.0);
        assertThat(data2.path("outputPricePerMillion").asDouble()).isEqualTo(8.0);
    }

    // ------------------------------------------------------------------ 工具方法

    private long createTask(String name, int perPaperPages) throws Exception {
        MvcResult result = mockMvc.perform(post("/api/tasks")
                        .contentType("application/json")
                        .content("{\"name\":\"" + name + "\",\"perPaperPages\":" + perPaperPages + "}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode node = json(result);
        assertThat(node.path("code").asInt()).isEqualTo(0);
        return node.path("data").path("id").asLong();
    }

    private JsonNode awaitGet(String url, java.util.function.Predicate<JsonNode> predicate, long timeoutMs)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        JsonNode last = null;
        while (System.currentTimeMillis() < deadline) {
            MvcResult result = mockMvc.perform(get(url)).andExpect(status().isOk()).andReturn();
            last = json(result).path("data");
            if (predicate.test(last)) {
                return last;
            }
            Thread.sleep(120);
        }
        throw new AssertionError("等待接口结果超时：" + url + "，最后一次结果=" + last);
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static MockMultipartFile file(String name, byte[] bytes) {
        return new MockMultipartFile("files", name, "image/png", bytes);
    }

    private static ChatResult chatResult(String content) {
        ChatResult result = new ChatResult();
        result.setContent(content);
        result.setElapsedMs(5);
        return result;
    }

    private static byte[] pngBytes(String text) throws IOException {
        BufferedImage image = new BufferedImage(400, 600, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 400, 600);
        g.setColor(Color.BLACK);
        g.setFont(new Font("SansSerif", Font.BOLD, 24));
        g.drawString(text == null ? "" : text, 20, 60);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    private static byte[] zipBytes(List<String> names, List<byte[]> contents) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out, StandardCharsets.UTF_8)) {
            for (int i = 0; i < names.size(); i++) {
                zos.putNextEntry(new ZipEntry(names.get(i)));
                zos.write(contents.get(i));
                zos.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private static byte[] twoPagePdf() throws IOException {
        try (PDDocument document = new PDDocument();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            document.addPage(new PDPage());
            document.addPage(new PDPage());
            document.save(out);
            return out.toByteArray();
        }
    }

    private static List<String> readZipEntryNames(byte[] zipBytes) throws IOException {
        List<String> names = new ArrayList<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                names.add(entry.getName());
            }
        }
        return names;
    }

    private static String readZipEntryContent(byte[] zipBytes, String name) throws IOException {
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zipBytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.getName().equals(name)) {
                    return new String(zis.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        throw new AssertionError("zip 中不存在条目：" + name);
    }
}
