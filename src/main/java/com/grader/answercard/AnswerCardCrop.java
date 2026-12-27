package com.grader.answercard;

import com.alibaba.fastjson2.JSONArray;
import lombok.Getter;

import java.awt.image.BufferedImage;

/**
 * 从整页裁切出的单块区域（选择题区 / 填空题区），
 * 提供裁切图局部 0~1000 坐标 → 整页 0~1000 坐标换算。
 */
@Getter
public class AnswerCardCrop {

    private final BufferedImage modelImage;
    private final JSONArray pageRegion;
    private final int cropX;
    private final int cropY;
    private final int cropWidth;
    private final int cropHeight;
    private final int pageWidth;
    private final int pageHeight;

    public AnswerCardCrop(BufferedImage modelImage, JSONArray pageRegion,
                          int cropX, int cropY, int cropWidth, int cropHeight,
                          int pageWidth, int pageHeight) {
        this.modelImage = modelImage;
        this.pageRegion = pageRegion;
        this.cropX = cropX;
        this.cropY = cropY;
        this.cropWidth = Math.max(1, cropWidth);
        this.cropHeight = Math.max(1, cropHeight);
        this.pageWidth = pageWidth;
        this.pageHeight = pageHeight;
    }

    public JSONArray toPageBox(JSONArray localBbox) {
        if (localBbox == null || localBbox.size() < 4) {
            return null;
        }
        double x1 = clampLocal(localBbox.getIntValue(0)) / 1000.0 * cropWidth + cropX;
        double y1 = clampLocal(localBbox.getIntValue(1)) / 1000.0 * cropHeight + cropY;
        double x2 = clampLocal(localBbox.getIntValue(2)) / 1000.0 * cropWidth + cropX;
        double y2 = clampLocal(localBbox.getIntValue(3)) / 1000.0 * cropHeight + cropY;
        int px1 = normalize(x1, pageWidth);
        int py1 = normalize(y1, pageHeight);
        int px2 = normalize(x2, pageWidth);
        int py2 = normalize(y2, pageHeight);
        if (px2 <= px1) px2 = Math.min(1000, px1 + 1);
        if (py2 <= py1) py2 = Math.min(1000, py1 + 1);
        JSONArray box = new JSONArray();
        box.add(px1);
        box.add(py1);
        box.add(px2);
        box.add(py2);
        return box;
    }

    public boolean isValid() {
        return modelImage != null && cropWidth >= 20 && cropHeight >= 20;
    }

    private static double clampLocal(int value) {
        return Math.max(0, Math.min(1000, value));
    }

    private static int normalize(double pixel, int total) {
        if (total <= 0) return 0;
        long value = Math.round(pixel / total * 1000);
        return (int) Math.max(0, Math.min(1000, value));
    }
}
