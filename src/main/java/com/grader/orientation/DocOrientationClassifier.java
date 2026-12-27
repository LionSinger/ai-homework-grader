package com.grader.orientation;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import com.grader.config.GraderProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;

/**
 * doc_ori 小模型本地推理（ONNX Runtime + Java2D 预处理，无 OpenCV 依赖）。
 *
 * <p>方向判定使用 {@code doc_ori.onnx} 模型，默认随包放在
 * {@code classpath:models/doc_ori/doc_ori.onnx}，可通过 {@code grader.orientation.model-path} 覆盖。</p>
 *
 * <p>模型输出 label N 表示「图片已经顺时针旋转了 N 度」：
 * 90 → 需逆时针转 90°（顺时针 270°）摆正；180 → 转 180°；270 → 顺时针转 90° 摆正。
 * 预处理与 mica-ppocr {@code DocOrientationPreprocessor} 同口径：
 * 短边缩放到 256 → 中心裁剪 224×224 → RGB 通道按 ImageNet mean/std 归一化 → CHW。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DocOrientationClassifier implements OrientationClassifier, AutoCloseable {

    private static final int CROP_SIZE = 224;
    private static final int RESIZE_SHORT = 256;
    private static final float[] MEAN = {0.485f, 0.456f, 0.406f};
    private static final float[] STD = {0.229f, 0.224f, 0.225f};
    private static final String DEFAULT_MODEL_RESOURCE = "models/doc_ori/doc_ori.onnx";

    private final GraderProperties properties;

    private OrtEnvironment environment;
    private OrtSession session;
    private String inputName;
    private String outputName;

    @PostConstruct
    public void init() {
        try {
            byte[] modelBytes = loadModelBytes();
            environment = OrtEnvironment.getEnvironment();
            session = environment.createSession(modelBytes, new OrtSession.SessionOptions());
            inputName = session.getInputNames().iterator().next();
            outputName = session.getOutputNames().iterator().next();
            log.info("[方向纠正] doc_ori 模型加载成功：{} bytes, input={}, output={}",
                    modelBytes.length, inputName, outputName);
        } catch (Exception e) {
            throw new IllegalStateException("加载 doc_ori 方向模型失败: " + e.getMessage(), e);
        }
    }

    private byte[] loadModelBytes() throws IOException {
        GraderProperties.Orientation config = properties.getOrientation();
        String modelPath = config == null ? null : StringUtils.trimToNull(config.getModelPath());
        if (modelPath != null) {
            Path path = Path.of(modelPath);
            if (!Files.isRegularFile(path)) {
                throw new IOException("配置的方向模型文件不存在：" + modelPath);
            }
            return Files.readAllBytes(path);
        }
        ClassPathResource resource = new ClassPathResource(DEFAULT_MODEL_RESOURCE);
        try (var in = resource.getInputStream()) {
            return in.readAllBytes();
        }
    }

    /**
     * 判定图片方向。ONNX 会话按单线程串行推理（文档页方向分类单页耗时毫秒级）。
     */
    @Override
    public synchronized Result classify(byte[] imageBytes) {
        if (session == null || environment == null) {
            throw new IllegalStateException("doc_ori 模型未初始化");
        }
        float[] data = preprocess(imageBytes);
        float[] probs = new float[4];
        long[] shape = {1, 3, CROP_SIZE, CROP_SIZE};
        try (OnnxTensor input = OnnxTensor.createTensor(environment, FloatBuffer.wrap(data), shape);
             OrtSession.Result result = session.run(Collections.singletonMap(inputName, input))) {
            OnnxTensor output = (OnnxTensor) result.get(outputName)
                    .orElseThrow(() -> new IllegalStateException("doc_ori 推理结果缺少输出：" + outputName));
            output.getFloatBuffer().get(probs);
        } catch (OrtException e) {
            throw new IllegalStateException("doc_ori 推理失败: " + e.getMessage(), e);
        }
        normalizeIfLogits(probs);
        int best = 0;
        for (int i = 1; i < probs.length; i++) {
            if (probs[i] > probs[best]) {
                best = i;
            }
        }
        return new Result(best * 90, probs[best]);
    }

    /**
     * 与 mica-ppocr 同口径的预处理：短边 256 缩放 → 中心裁剪 224 → RGB 归一化 → CHW。
     */
    private float[] preprocess(byte[] imageBytes) {
        if (imageBytes == null || imageBytes.length == 0) {
            throw new IllegalArgumentException("图片内容为空");
        }
        BufferedImage source;
        try {
            source = ImageIO.read(new ByteArrayInputStream(imageBytes));
        } catch (IOException e) {
            throw new IllegalArgumentException("图片解码失败: " + e.getMessage(), e);
        }
        if (source == null) {
            throw new IllegalArgumentException("图片格式不受支持或文件已损坏");
        }
        int srcW = source.getWidth();
        int srcH = source.getHeight();
        int shortSide = Math.min(srcW, srcH);
        int newW = srcW;
        int newH = srcH;
        if (shortSide != RESIZE_SHORT) {
            double ratio = (double) RESIZE_SHORT / shortSide;
            newW = (int) Math.round(srcW * ratio);
            newH = (int) Math.round(srcH * ratio);
        }
        BufferedImage resized = new BufferedImage(newW, newH, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = resized.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.drawImage(source, 0, 0, newW, newH, null);
        } finally {
            g.dispose();
        }
        int x0 = Math.max(0, (newW - CROP_SIZE) / 2);
        int y0 = Math.max(0, (newH - CROP_SIZE) / 2);
        int hw = CROP_SIZE * CROP_SIZE;
        float[] chw = new float[3 * hw];
        int[] row = new int[CROP_SIZE];
        for (int r = 0; r < CROP_SIZE; r++) {
            int yy = Math.min(newH - 1, y0 + r);
            resized.getRGB(x0, yy, CROP_SIZE, 1, row, 0, CROP_SIZE);
            int base = r * CROP_SIZE;
            for (int c = 0; c < CROP_SIZE; c++) {
                int rgb = row[c];
                float red = ((rgb >> 16) & 0xFF) / 255.0f;
                float green = ((rgb >> 8) & 0xFF) / 255.0f;
                float blue = (rgb & 0xFF) / 255.0f;
                int index = base + c;
                chw[index] = (red - MEAN[0]) / STD[0];
                chw[hw + index] = (green - MEAN[1]) / STD[1];
                chw[2 * hw + index] = (blue - MEAN[2]) / STD[2];
            }
        }
        return chw;
    }

    /**
     * 模型输出已是概率时保持原样；若为 logits 则做一次 softmax。
     */
    private static void normalizeIfLogits(float[] probs) {
        double sum = 0;
        boolean inRange = true;
        for (float prob : probs) {
            sum += prob;
            if (prob < -1e-5f || prob > 1.00001f) {
                inRange = false;
            }
        }
        if (inRange && Math.abs(sum - 1.0) <= 0.05) {
            return;
        }
        float max = Float.NEGATIVE_INFINITY;
        for (float prob : probs) {
            if (prob > max) {
                max = prob;
            }
        }
        double denom = 0;
        for (int i = 0; i < probs.length; i++) {
            probs[i] = (float) Math.exp(probs[i] - max);
            denom += probs[i];
        }
        for (int i = 0; i < probs.length; i++) {
            probs[i] = (float) (probs[i] / denom);
        }
    }

    @PreDestroy
    @Override
    public void close() {
        if (session != null) {
            try {
                session.close();
            } catch (OrtException e) {
                log.warn("[方向纠正] 关闭 doc_ori 会话失败：{}", e.getMessage());
            }
        }
    }
}
