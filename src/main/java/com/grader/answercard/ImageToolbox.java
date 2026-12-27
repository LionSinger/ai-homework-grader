package com.grader.answercard;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.ConvolveOp;
import java.awt.image.Kernel;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.Iterator;

/**
 * 答题卡流程所需的纯 Java 图像工具（裁剪、缩放、锐化、JPEG Data URI）。
 * 图片处理公共工具。
 */
public final class ImageToolbox {

    private ImageToolbox() {
    }

    public static BufferedImage decode(byte[] bytes) throws IOException {
        return ImageIO.read(new ByteArrayInputStream(bytes));
    }

    public static BufferedImage toRgb(BufferedImage source) {
        if (source.getType() == BufferedImage.TYPE_INT_RGB) {
            return source;
        }
        BufferedImage rgb = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rgb.createGraphics();
        try {
            g.setColor(Color.WHITE);
            g.fillRect(0, 0, source.getWidth(), source.getHeight());
            g.drawImage(source, 0, 0, null);
        } finally {
            g.dispose();
        }
        return rgb;
    }

    /**
     * 按归一化比例裁剪（x/y/w/h 均为 0~1）。
     */
    public static BufferedImage crop(BufferedImage source, double x, double y, double w, double h) {
        int sourceWidth = source.getWidth();
        int sourceHeight = source.getHeight();
        double clampedX = clamp(x);
        double clampedY = clamp(y);
        double clampedW = Math.min(clamp(w), 1.0 - clampedX);
        double clampedH = Math.min(clamp(h), 1.0 - clampedY);
        if (clampedW <= 0 || clampedH <= 0) {
            throw new IllegalArgumentException("裁剪区域无效: x=" + x + ", y=" + y + ", w=" + w + ", h=" + h);
        }
        int px = (int) Math.round(clampedX * sourceWidth);
        int py = (int) Math.round(clampedY * sourceHeight);
        int pw = Math.max(1, (int) Math.round(clampedW * sourceWidth));
        int ph = Math.max(1, (int) Math.round(clampedH * sourceHeight));
        px = Math.min(px, sourceWidth - 1);
        py = Math.min(py, sourceHeight - 1);
        pw = Math.min(pw, sourceWidth - px);
        ph = Math.min(ph, sourceHeight - py);
        BufferedImage cropped = new BufferedImage(pw, ph, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = cropped.createGraphics();
        try {
            graphics.drawImage(source, 0, 0, pw, ph, px, py, px + pw, py + ph, null);
        } finally {
            graphics.dispose();
        }
        return cropped;
    }

    public static BufferedImage scaleToLongEdge(BufferedImage source, int targetLongEdge, int maxLongEdge) {
        int longEdge = Math.max(source.getWidth(), source.getHeight());
        double scale = (double) targetLongEdge / longEdge;
        int scaledLong = (int) Math.round(longEdge * Math.max(scale, 0.01));
        if (scaledLong > maxLongEdge) {
            scale = (double) maxLongEdge / longEdge;
        }
        int width = Math.max(1, (int) Math.round(source.getWidth() * scale));
        int height = Math.max(1, (int) Math.round(source.getHeight() * scale));
        BufferedImage target = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = target.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.drawImage(source, 0, 0, width, height, null);
        } finally {
            g.dispose();
        }
        return target;
    }

    public static BufferedImage sharpen(BufferedImage source) {
        BufferedImage rgbImage = toRgb(source);
        float amount = 0.6f;
        float[] kernel = {
                0f, -amount, 0f,
                -amount, 1f + 4f * amount, -amount,
                0f, -amount, 0f};
        BufferedImage target = new BufferedImage(rgbImage.getWidth(), rgbImage.getHeight(), BufferedImage.TYPE_INT_RGB);
        new ConvolveOp(new Kernel(3, 3, kernel), ConvolveOp.EDGE_NO_OP, null).filter(rgbImage, target);
        return target;
    }

    public static byte[] toJpegBytes(BufferedImage image) {
        BufferedImage rgbImage = toRgb(image);
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) {
            throw new IllegalStateException("当前运行环境不支持 JPEG 编码");
        }
        ImageWriter writer = writers.next();
        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
             ImageOutputStream ios = ImageIO.createImageOutputStream(out)) {
            writer.setOutput(ios);
            ImageWriteParam param = writer.getDefaultWriteParam();
            if (param.canWriteCompressed()) {
                param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                param.setCompressionQuality(0.95f);
            }
            writer.write(null, new IIOImage(rgbImage, null, null), param);
            ios.flush();
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("JPEG 编码失败: " + e.getMessage(), e);
        } finally {
            writer.dispose();
        }
    }

    public static String toJpegDataUri(BufferedImage image) {
        return "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(toJpegBytes(image));
    }

    private static double clamp(double value) {
        return Math.max(0, Math.min(1, value));
    }
}
