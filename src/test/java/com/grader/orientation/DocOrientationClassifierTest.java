package com.grader.orientation;

import com.grader.config.GraderProperties;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * doc_ori ONNX 模型加载与预处理冒烟测试（内置资源模型 + ONNX Runtime 本机库）。
 */
class DocOrientationClassifierTest {

    @Test
    void shouldLoadBundledModelAndClassifyImage() throws Exception {
        DocOrientationClassifier classifier = new DocOrientationClassifier(new GraderProperties());
        classifier.init();
        try {
            OrientationClassifier.Result result = classifier.classify(documentImage());
            assertThat(result).isNotNull();
            assertThat(result.labelDegrees()).isIn(0, 90, 180, 270);
            assertThat(result.score()).isBetween(0.0, 1.0);
        } finally {
            classifier.close();
        }
    }

    private static byte[] documentImage() throws IOException {
        BufferedImage image = new BufferedImage(600, 800, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, 600, 800);
            g.setColor(Color.BLACK);
            g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 28));
            for (int line = 0; line < 12; line++) {
                g.drawString("ENGLISH TEST PAPER PAGE " + (line + 1), 40, 80 + line * 55);
            }
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }
}
