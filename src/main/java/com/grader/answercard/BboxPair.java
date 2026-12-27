package com.grader.answercard;

import com.alibaba.fastjson2.JSONArray;
import lombok.Data;

/**
 * 三框坐标对：题号框 id_bbox_2d / 作答内容框 ans_bbox_2d / 作答区域框 area_bbox_2d。
 * 归一化坐标 0~1000。
 */
@Data
public class BboxPair {

    /** 宽或高不超过该值即视为退化框（归一化坐标基数 1000） */
    private static final int DEGENERATE_BBOX_MAX_SPAN = 1;

    private JSONArray idBbox;
    private JSONArray ansBbox;
    private JSONArray areaBbox;

    public boolean isIdBboxUsable() {
        return idBbox != null && idBbox.size() >= 4 && !isZeroBbox(idBbox) && !isDegenerateBbox(idBbox);
    }

    public boolean isAnsBboxUsable() {
        return ansBbox != null && ansBbox.size() >= 4 && !isZeroBbox(ansBbox) && !isDegenerateBbox(ansBbox);
    }

    public boolean isAreaBboxUsable() {
        return areaBbox != null && areaBbox.size() >= 4 && !isZeroBbox(areaBbox) && !isDegenerateBbox(areaBbox);
    }

    public boolean isIdBboxDegenerate() {
        return isDegenerateBbox(idBbox);
    }

    public boolean isAnsBboxDegenerate() {
        return isDegenerateBbox(ansBbox);
    }

    public static boolean isDegenerateBbox(JSONArray bbox) {
        if (bbox == null || bbox.size() < 4) {
            return false;
        }
        try {
            return (bbox.getIntValue(2) - bbox.getIntValue(0)) <= DEGENERATE_BBOX_MAX_SPAN
                    || (bbox.getIntValue(3) - bbox.getIntValue(1)) <= DEGENERATE_BBOX_MAX_SPAN;
        } catch (Exception ignore) {
            return false;
        }
    }

    public static boolean isZeroBbox(JSONArray bbox) {
        if (bbox == null || bbox.size() < 4) {
            return true;
        }
        try {
            for (int i = 0; i < 4; i++) {
                if (bbox.getIntValue(i) != 0) {
                    return false;
                }
            }
            return true;
        } catch (Exception ignore) {
            return false;
        }
    }

    /**
     * 把坐标数组规整为 [x1,y1,x2,y2]（缺失/全零/非法时返回 null）。
     */
    public static JSONArray normalize(JSONArray bbox) {
        if (bbox == null || bbox.size() < 4 || isZeroBbox(bbox)) {
            return null;
        }
        int x1 = clamp(bbox.getIntValue(0));
        int y1 = clamp(bbox.getIntValue(1));
        int x2 = clamp(bbox.getIntValue(2));
        int y2 = clamp(bbox.getIntValue(3));
        if (x2 <= x1 || y2 <= y1) {
            return null;
        }
        JSONArray result = new JSONArray();
        result.add(x1);
        result.add(y1);
        result.add(x2);
        result.add(y2);
        return result;
    }

    private static int clamp(int v) {
        return Math.max(0, Math.min(1000, v));
    }
}
