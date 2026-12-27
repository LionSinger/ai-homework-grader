package com.grader;

import com.grader.config.GraderProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/**
 * 独立 AI 作业批改服务入口。
 *
 * <p>不依赖外部中间件（Nacos / Dubbo / Redis / PowerJob / MinIO / MySQL），
 * 数据与文件全部落在本地 {@code grader.data-dir} 目录。</p>
 */
@SpringBootApplication
@EnableConfigurationProperties(GraderProperties.class)
public class GraderApplication {

    public static void main(String[] args) {
        SpringApplication.run(GraderApplication.class, args);
    }
}
