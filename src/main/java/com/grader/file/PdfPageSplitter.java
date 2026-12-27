package com.grader.file;

import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.rendering.PDFRenderer;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

/**
 * PDF 逐页渲染为 PNG（200 DPI），渲染一页回调一页，避免多页同时驻留内存。

 */
@Slf4j
public class PdfPageSplitter {

    @FunctionalInterface
    public interface PageConsumer {
        void accept(int pageNo, byte[] pngBytes) throws Exception;
    }

    /**
     * @param pdfBytes PDF 字节
     * @param dpi      渲染 DPI
     * @param maxPage  允许的最大页数
     * @param consumer 单页回调（页码从 1 开始）
     * @return PDF 总页数
     */
    public int split(byte[] pdfBytes, float dpi, int maxPage, PageConsumer consumer) throws IOException {
        if (pdfBytes == null || pdfBytes.length == 0) {
            throw new IOException("PDF 内容为空");
        }
        try (PDDocument document = PDDocument.load(pdfBytes)) {
            int totalPages = document.getNumberOfPages();
            if (totalPages <= 0) {
                throw new IOException("PDF 无有效页面");
            }
            if (totalPages > maxPage) {
                throw new IOException("PDF 页数超过上限（" + maxPage + " 页），当前 " + totalPages + " 页");
            }
            PDFRenderer renderer = new PDFRenderer(document);
            log.info("[PDF 拆页] 开始：总页数={}, dpi={}", totalPages, dpi);
            for (int pageIndex = 0; pageIndex < totalPages; pageIndex++) {
                BufferedImage image = renderer.renderImageWithDPI(pageIndex, dpi);
                byte[] pngBytes;
                try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                    ImageIO.write(image, "png", out);
                    pngBytes = out.toByteArray();
                }
                try {
                    consumer.accept(pageIndex + 1, pngBytes);
                } catch (IOException e) {
                    throw e;
                } catch (Exception e) {
                    throw new IOException("PDF 拆页处理失败，页码：" + (pageIndex + 1), e);
                }
            }
            return totalPages;
        }
    }
}
