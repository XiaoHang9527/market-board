package cn.marketboard.tv;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.view.View;

/**
 * 菜谱大图上的压暗层。
 *
 * <p>旧实现整条渐变从图片顶部一路压到 95% 不透明，菜品基本被埋在暗色里，看着又暗又糊。
 * 现在只在图片下半部分留一条窄渐变，保证菜品始终清清楚楚，文字区域仍然压得够暗——
 * 菜名、主料、做法都带阴影，压在 60%~87% 的深色上依然好读。</p>
 */
final class PhotoScrim extends View {

    private static final int BASE = 0x12081811;
    private static final int[] COLORS = {
            0x00081811, 0x00081811, 0x3D081811, 0xA6081811, 0xDE081811
    };
    private static final float[] STOPS = {0f, 0.46f, 0.72f, 0.89f, 1f};

    private final Paint basePaint = new Paint();
    private final Paint gradientPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    PhotoScrim(Context context) {
        super(context);
        basePaint.setColor(BASE);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        gradientPaint.setShader(new LinearGradient(0f, 0f, 0f, height,
                COLORS, STOPS, Shader.TileMode.CLAMP));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.drawRect(0f, 0f, getWidth(), getHeight(), basePaint);
        canvas.drawRect(0f, 0f, getWidth(), getHeight(), gradientPaint);
    }
}
