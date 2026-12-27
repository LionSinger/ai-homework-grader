package com.grader.grading;

import com.alibaba.fastjson2.JSONArray;
import org.apache.commons.lang3.StringUtils;

/**
 * 归一化坐标（0~1000）解析与像素换算。
 */
public final class BboxUtil {

    private BboxUtil() {
    }

    /**
     * 解析坐标字符串 [x1,y1,x2,y2]；无效或全 0 返回 null。
     */
    public static int[] parse(String bbox) {
        if (StringUtils.isBlank(bbox)) {
            return null;
        }
        try {
            JSONArray arr = JSONArray.parse(bbox);
            if (arr == null || arr.size() < 4) {
                return null;
            }
            int[] v = new int[4];
            for (int i = 0; i < 4; i++) {
                double d = Double.parseDouble(String.valueOf(arr.get(i)).trim());
                v[i] = (int) Math.round(d);
            }
            if (v[0] == 0 && v[1] == 0 && v[2] == 0 && v[3] == 0) {
                return null;
            }
            if (v[2] <= v[0] || v[3] <= v[1]) {
                return null;
            }
            for (int i = 0; i < 4; i++) {
                v[i] = Math.max(0, Math.min(1000, v[i]));
            }
            if (v[2] <= v[0] || v[3] <= v[1]) {
                return null;
            }
            return v;
        } catch (Exception e) {
            return null;
        }
    }

    public static String format(int[] v) {
        if (v == null || v.length < 4) {
            return null;
        }
        return "[" + v[0] + "," + v[1] + "," + v[2] + "," + v[3] + "]";
    }

    /**
     * 归一化坐标转像素坐标 [x1,y1,x2,y2]。
     */
    public static int[] toPixels(String bbox, int width, int height) {
        int[] norm = parse(bbox);
        if (norm == null) {
            return null;
        }
        int x1 = (int) Math.floor(norm[0] * width / 1000.0);
        int y1 = (int) Math.floor(norm[1] * height / 1000.0);
        int x2 = (int) Math.ceil(norm[2] * width / 1000.0);
        int y2 = (int) Math.ceil(norm[3] * height / 1000.0);
        x1 = Math.max(0, Math.min(width - 1, x1));
        y1 = Math.max(0, Math.min(height - 1, y1));
        x2 = Math.max(x1 + 1, Math.min(width, x2));
        y2 = Math.max(y1 + 1, Math.min(height, y2));
        return new int[]{x1, y1, x2, y2};
    }
}
