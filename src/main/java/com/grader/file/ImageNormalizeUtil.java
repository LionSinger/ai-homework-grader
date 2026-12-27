package com.grader.file;

import com.drew.imaging.ImageMetadataReader;
import com.drew.metadata.Metadata;
import com.drew.metadata.exif.ExifIFD0Directory;
import lombok.extern.slf4j.Slf4j;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

/**
 * 图片规整：按 EXIF Orientation 旋正，并输出统一格式（JPEG 或 PNG）。
 */
@Slf4j
public final class ImageNormalizeUtil {

    private ImageNormalizeUtil() {
    }

    public record NormalizedImage(byte[] bytes, String extension, int width, int height) {
    }

    /**
     * 解码图片、按 EXIF 方向旋正后编码输出。
     *
     * @param inputBytes 原始图片字节
     * @param preferJpeg 是否优先编码为 JPEG（照片类输入）；PNG 等无损输入仍输出 PNG
     */
    public static NormalizedImage normalize(byte[] inputBytes, boolean preferJpeg) {
        if (inputBytes == null || inputBytes.length == 0) {
            throw new IllegalArgumentException("图片内容为空");
        }
        int orientation = readExifOrientation(inputBytes);
        BufferedImage source;
        try {
            source = ImageIO.read(new ByteArrayInputStream(inputBytes));
        } catch (IOException e) {
            throw new IllegalArgumentException("图片解码失败: " + e.getMessage(), e);
        }
        if (source == null) {
            throw new IllegalArgumentException("图片格式不受支持或文件已损坏");
        }
        BufferedImage fixed = applyOrientation(source, orientation);
        boolean jpeg = preferJpeg;
        try {
            byte[] out = encode(fixed, jpeg);
            return new NormalizedImage(out, jpeg ? "jpg" : "png", fixed.getWidth(), fixed.getHeight());
        } catch (IOException e) {
            throw new IllegalStateException("图片编码失败: " + e.getMessage(), e);
        }
    }

    /**
     * 将图片按顺时针角度旋转（仅支持 0/90/180/270），保持原有编码格式（JPEG 或 PNG）。
     *
     * @param inputBytes       原始图片字节
     * @param clockwiseDegrees 顺时针旋转角度（0/90/180/270）
     */
    public static NormalizedImage rotateClockwise(byte[] inputBytes, int clockwiseDegrees) {
        if (inputBytes == null || inputBytes.length == 0) {
            throw new IllegalArgumentException("图片内容为空");
        }
        int degrees = ((clockwiseDegrees % 360) + 360) % 360;
        if (degrees % 90 != 0) {
            throw new IllegalArgumentException("旋转角度只能是 0/90/180/270，实际=" + clockwiseDegrees);
        }
        BufferedImage source;
        try {
            source = ImageIO.read(new ByteArrayInputStream(inputBytes));
        } catch (IOException e) {
            throw new IllegalArgumentException("图片解码失败: " + e.getMessage(), e);
        }
        if (source == null) {
            throw new IllegalArgumentException("图片格式不受支持或文件已损坏");
        }
        boolean jpeg = isJpeg(inputBytes);
        int orientation = switch (degrees) {
            case 0 -> 1;
            case 90 -> 6;
            case 180 -> 3;
            default -> 8;
        };
        BufferedImage rotated = applyOrientation(source, orientation);
        try {
            byte[] out = encode(rotated, jpeg);
            return new NormalizedImage(out, jpeg ? "jpg" : "png", rotated.getWidth(), rotated.getHeight());
        } catch (IOException e) {
            throw new IllegalStateException("图片编码失败: " + e.getMessage(), e);
        }
    }

    private static boolean isJpeg(byte[] bytes) {
        return bytes.length >= 3 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8;
    }

    private static int readExifOrientation(byte[] bytes) {
        try {
            Metadata metadata = ImageMetadataReader.readMetadata(new ByteArrayInputStream(bytes));
            ExifIFD0Directory dir = metadata.getFirstDirectoryOfType(ExifIFD0Directory.class);
            if (dir != null && dir.containsTag(ExifIFD0Directory.TAG_ORIENTATION)) {
                int orientation = dir.getInt(ExifIFD0Directory.TAG_ORIENTATION);
                return orientation >= 1 && orientation <= 8 ? orientation : 1;
            }
        } catch (Exception e) {
            log.debug("[图片规整] EXIF 解析失败，按原图处理: {}", e.getMessage());
        }
        return 1;
    }

    /**
     * 按 EXIF Orientation 重排像素。
     * 1 正常；2 水平镜像；3 旋转180°；4 垂直镜像；5 转置；6 顺时针90°；7 旋转90°再水平镜像；8 逆时针90°。
     */
    static BufferedImage applyOrientation(BufferedImage src, int orientation) {
        if (orientation == 1) {
            return src;
        }
        int w = src.getWidth();
        int h = src.getHeight();
        boolean swap = orientation >= 5 && orientation <= 8;
        int destW = swap ? h : w;
        int destH = swap ? w : h;
        int[] srcPixels = src.getRGB(0, 0, w, h, null, 0, w);
        int[] destPixels = new int[destW * destH];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int px = srcPixels[y * w + x];
                int dx;
                int dy;
                switch (orientation) {
                    case 2 -> {
                        dx = w - 1 - x;
                        dy = y;
                    }
                    case 3 -> {
                        dx = w - 1 - x;
                        dy = h - 1 - y;
                    }
                    case 4 -> {
                        dx = x;
                        dy = h - 1 - y;
                    }
                    case 5 -> {
                        dx = y;
                        dy = x;
                    }
                    case 6 -> {
                        dx = h - 1 - y;
                        dy = x;
                    }
                    case 7 -> {
                        dx = h - 1 - y;
                        dy = w - 1 - x;
                    }
                    case 8 -> {
                        dx = y;
                        dy = w - 1 - x;
                    }
                    default -> {
                        dx = x;
                        dy = y;
                    }
                }
                destPixels[dy * destW + dx] = px;
            }
        }
        BufferedImage dest = new BufferedImage(destW, destH, BufferedImage.TYPE_INT_RGB);
        dest.setRGB(0, 0, destW, destH, destPixels, 0, destW);
        return dest;
    }

    private static byte[] encode(BufferedImage image, boolean jpeg) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (jpeg) {
            // 白底铺底，避免透明区域编码成黑色
            BufferedImage rgb = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
            var g = rgb.createGraphics();
            g.setColor(java.awt.Color.WHITE);
            g.fillRect(0, 0, image.getWidth(), image.getHeight());
            g.drawImage(image, 0, 0, null);
            g.dispose();
            ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(0.92f);
            try (ImageOutputStream ios = ImageIO.createImageOutputStream(out)) {
                writer.setOutput(ios);
                writer.write(null, new IIOImage(rgb, null, null), param);
            } finally {
                writer.dispose();
            }
            return out.toByteArray();
        }
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }
}
