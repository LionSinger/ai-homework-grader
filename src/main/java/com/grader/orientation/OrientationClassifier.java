package com.grader.orientation;

/**
 * 单页方向分类器：判定图片当前朝向（由本地 doc_ori ONNX 小模型实现）。
 */
public interface OrientationClassifier {

    /**
     * 判定单页图片方向。
     *
     * @param imageBytes 页面图片字节
     * @return 方向判定结果；labelDegrees 为图片已经顺时针旋转的角度（0/90/180/270），score 为置信度（0~1）
     */
    Result classify(byte[] imageBytes);

    /**
     * 方向判定结果。
     *
     * @param labelDegrees 图片已经顺时针旋转的角度（0/90/180/270）
     * @param score        置信度（0~1）
     */
    record Result(int labelDegrees, double score) {
    }
}
