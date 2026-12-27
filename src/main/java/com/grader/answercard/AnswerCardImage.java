package com.grader.answercard;

import com.alibaba.fastjson2.JSONArray;
import lombok.Getter;

import java.awt.image.BufferedImage;

/**
 * 涂卡区裁切结果：彩色裁切图（送模型）+ 二值放大图（本地 CV）+ 坐标复位基准。
 */
@Getter
public class AnswerCardImage {

    private final BufferedImage colorCard;
    private final BufferedImage binaryCard;
    private final int cardPixelWidth;
    private final int cardPixelHeight;
    private final int cropX;
    private final int cropY;
    private final int pageWidth;
    private final int pageHeight;

    public AnswerCardImage(BufferedImage colorCard, BufferedImage binaryCard,
                           int cardPixelWidth, int cardPixelHeight,
                           int cropX, int cropY, int pageWidth, int pageHeight) {
        this.colorCard = colorCard;
        this.binaryCard = binaryCard;
        this.cardPixelWidth = Math.max(1, cardPixelWidth);
        this.cardPixelHeight = Math.max(1, cardPixelHeight);
        this.cropX = cropX;
        this.cropY = cropY;
        this.pageWidth = pageWidth;
        this.pageHeight = pageHeight;
    }

    public int toPageX(int localX) {
        return normalize(cropX + toCardPixelX(localX), pageWidth);
    }

    public int toPageY(int localY) {
        return normalize(cropY + toCardPixelY(localY), pageHeight);
    }

    public int toCardPixelX(int localX) {
        return (int) Math.round(localX * (double) cardPixelWidth / binaryCard.getWidth());
    }

    public int toCardPixelY(int localY) {
        return (int) Math.round(localY * (double) cardPixelHeight / binaryCard.getHeight());
    }

    /**
     * 二值图局部矩形 → 整页归一化 bbox [x1,y1,x2,y2]。
     */
    public JSONArray toPageBox(int x1, int y1, int x2, int y2) {
        int px1 = toPageX(x1);
        int py1 = toPageY(y1);
        int px2 = toPageX(x2);
        int py2 = toPageY(y2);
        if (px2 <= px1) px2 = Math.min(1000, px1 + 1);
        if (py2 <= py1) py2 = Math.min(1000, py1 + 1);
        JSONArray box = new JSONArray();
        box.add(px1);
        box.add(py1);
        box.add(px2);
        box.add(py2);
        return box;
    }

    private static int normalize(double pixel, int total) {
        if (total <= 0) return 0;
        long value = Math.round(pixel / total * 1000);
        return (int) Math.max(0, Math.min(1000, value));
    }
}
