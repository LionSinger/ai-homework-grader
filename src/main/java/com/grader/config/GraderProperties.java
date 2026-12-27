package com.grader.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 独立服务配置项（application.yml 中 grader.*）。
 */
@Data
@ConfigurationProperties(prefix = "grader")
public class GraderProperties {

    /** 数据根目录：数据库、上传文件、标注图、导出包 */
    private String dataDir = "./data";

    private Grading grading = new Grading();

    private Paper paper = new Paper();

    private Upload upload = new Upload();

    private Model model = new Model();

    private Orientation orientation = new Orientation();

    @Data
    public static class Grading {
        /** 并发批改的作业组数量 */
        private int concurrency = 2;
        /** 单组最大尝试次数（含首次） */
        private int maxAttempts = 2;
        /** 重试退避毫秒 */
        private long retryBackoffMs = 2000L;
    }

    @Data
    public static class Paper {
        /** 原卷分析最大页数 */
        private int maxPages = 20;
    }

    @Data
    public static class Upload {
        /** 单个 PDF 最大拆页数 */
        private int maxPdfPages = 100;
    }

    @Data
    public static class Orientation {
        /** 是否启用拆页后的方向纠正 */
        private boolean enabled = true;
        /** doc_ori 方向模型文件路径；留空使用 classpath 内置模型 */
        private String modelPath = "";
        /** 低置信阈值：低于该值不参与整批规律众数统计 */
        private double lowConf = 0.5D;
        /** 规律复杂度惩罚（越大越保守、越倾向合并为少段） */
        private double lambda = 2.0D;
        /** 规律周期搜索上限 */
        private int maxPeriod = 24;

        public double effectiveLowConf() {
            return lowConf <= 0 || lowConf >= 1 ? 0.5D : lowConf;
        }

        public double effectiveLambda() {
            return lambda <= 0 ? 2.0D : lambda;
        }

        public int effectiveMaxPeriod() {
            return maxPeriod <= 0 ? 24 : maxPeriod;
        }
    }

    @Data
    public static class Model {
        /** DASHSCOPE 或 OPENAI */
        private String protocol = "DASHSCOPE";
        private String baseUrl = "https://dashscope.aliyuncs.com/api/v1";
        private String apiKey = "";
        private String model = "qwen3-vl-plus";
        /** 坐标定位使用的模型；空表示与批改模型相同 */
        private String locationModel = "";
        private double temperature = 0.1;
        private int maxTokens = 8192;
        private boolean thinking = false;
        /** 输入 token 单价（元/百万 tokens），用于估算每份作业费用 */
        private double inputPricePerMillion = 0.0;
        /** 输出 token 单价（元/百万 tokens） */
        private double outputPricePerMillion = 0.0;
        private int connectTimeoutSeconds = 15;
        private int readTimeoutSeconds = 300;
    }
}
