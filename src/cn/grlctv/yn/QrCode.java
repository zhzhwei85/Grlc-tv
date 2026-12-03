package cn.grlctv.yn;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;

/** Draws {@link QrMatrix} as a sharp bitmap: one pixel per module, then a nearest-neighbour scale. */
final class QrCode {
    private QrCode() {}

    static Bitmap bitmap(String text, int pixels) {
        boolean[][] modules = QrMatrix.encode(text);
        if (modules == null || pixels <= 0) return null;
        int size = modules.length, quiet = 4, total = size + quiet * 2;
        Bitmap raw = Bitmap.createBitmap(total, total, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(raw);
        canvas.drawColor(Color.WHITE);
        Paint paint = new Paint();
        paint.setColor(Color.BLACK);
        for (int y = 0; y < size; y++)
            for (int x = 0; x < size; x++)
                if (modules[y][x]) canvas.drawRect(x + quiet, y + quiet, x + quiet + 1, y + quiet + 1, paint);
        Bitmap scaled = Bitmap.createScaledBitmap(raw, pixels, pixels, false);
        raw.recycle();
        return scaled;
    }
}
