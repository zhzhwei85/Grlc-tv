package cn.grlctv.yn;

/**
 * A small QR Code encoder for the one thing Grlc needs: a short http:// address on the phone page.
 * Byte mode, version 3, error correction M, mask 0. Version 3-M is a single Reed-Solomon block
 * (44 data + 26 error codewords), so no interleaving groups are involved; that keeps this file short
 * enough to audit. Longer text simply returns null and the caller shows the address without a code.
 */
public final class QrMatrix {
    public static final int SIZE = 29;
    private static final int DATA_CODEWORDS = 44;
    private static final int ECC_CODEWORDS = 26;
    private static final int MASK = 0;

    private final boolean[][] modules = new boolean[SIZE][SIZE];
    private final boolean[][] function = new boolean[SIZE][SIZE];

    private QrMatrix() {}

    /** Returns [row][column] modules, or null when the text does not fit version 3. */
    public static boolean[][] encode(String text) {
        byte[] payload;
        try { payload = text.getBytes("UTF-8"); } catch (Exception e) { return null; }
        if (payload.length > DATA_CODEWORDS - 2) return null;
        return new QrMatrix().build(payload);
    }

    private boolean[][] build(byte[] payload) {
        drawFunctionPatterns();
        byte[] data = makeData(payload);
        byte[] all = new byte[DATA_CODEWORDS + ECC_CODEWORDS];
        System.arraycopy(data, 0, all, 0, DATA_CODEWORDS);
        int[] ecc = reedSolomon(data);
        for (int i = 0; i < ECC_CODEWORDS; i++) all[DATA_CODEWORDS + i] = (byte) ecc[i];
        drawCodewords(all);
        applyMask();
        return modules;
    }

    private void drawFunctionPatterns() {
        for (int i = 0; i < SIZE; i++) {
            setFunction(6, i, i % 2 == 0);
            setFunction(i, 6, i % 2 == 0);
        }
        drawFinder(3, 3);
        drawFinder(SIZE - 4, 3);
        drawFinder(3, SIZE - 4);
        // Version 3 has one alignment pattern, centred at (22, 22).
        drawAlignment(22, 22);
        drawFormatBits();
    }

    private void drawFinder(int cx, int cy) {
        for (int dy = -4; dy <= 4; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                int dist = Math.max(Math.abs(dx), Math.abs(dy));
                int x = cx + dx, y = cy + dy;
                if (x >= 0 && x < SIZE && y >= 0 && y < SIZE) setFunction(x, y, dist != 2 && dist != 4);
            }
        }
    }

    private void drawAlignment(int cx, int cy) {
        for (int dy = -2; dy <= 2; dy++)
            for (int dx = -2; dx <= 2; dx++)
                setFunction(cx + dx, cy + dy, Math.max(Math.abs(dx), Math.abs(dy)) != 1);
    }

    private void drawFormatBits() {
        int data = MASK; // error level M is 0b00, so the five data bits are just the mask number
        int rem = data;
        for (int i = 0; i < 10; i++) rem = (rem << 1) ^ ((rem >>> 9) * 0x537);
        int bits = ((data << 10) | rem) ^ 0x5412;
        for (int i = 0; i <= 5; i++) setFunction(8, i, bit(bits, i));
        setFunction(8, 7, bit(bits, 6));
        setFunction(8, 8, bit(bits, 7));
        setFunction(7, 8, bit(bits, 8));
        for (int i = 9; i < 15; i++) setFunction(14 - i, 8, bit(bits, i));
        for (int i = 0; i < 8; i++) setFunction(SIZE - 1 - i, 8, bit(bits, i));
        for (int i = 8; i < 15; i++) setFunction(8, SIZE - 15 + i, bit(bits, i));
        setFunction(8, SIZE - 8, true);
    }

    private void setFunction(int x, int y, boolean dark) {
        modules[y][x] = dark;
        function[y][x] = true;
    }

    private byte[] makeData(byte[] payload) {
        Bits bits = new Bits();
        bits.append(0x4, 4);            // byte mode
        bits.append(payload.length, 8); // version 3 uses an 8-bit length field
        for (byte b : payload) bits.append(b & 0xFF, 8);
        int capacity = DATA_CODEWORDS * 8;
        bits.append(0, Math.min(4, capacity - bits.size()));
        bits.append(0, (8 - bits.size() % 8) % 8);
        for (int pad = 0xEC; bits.size() < capacity; pad ^= 0xEC ^ 0x11) bits.append(pad, 8);
        byte[] out = new byte[DATA_CODEWORDS];
        for (int i = 0; i < out.length; i++) out[i] = (byte) bits.byteAt(i);
        return out;
    }

    private void drawCodewords(byte[] all) {
        int i = 0;
        for (int right = SIZE - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            for (int vert = 0; vert < SIZE; vert++) {
                for (int j = 0; j < 2; j++) {
                    int x = right - j;
                    boolean upward = ((right + 1) & 2) == 0;
                    int y = upward ? SIZE - 1 - vert : vert;
                    if (!function[y][x] && i < all.length * 8) {
                        modules[y][x] = bit(all[i >>> 3], 7 - (i & 7));
                        i++;
                    }
                }
            }
        }
    }

    private void applyMask() {
        for (int y = 0; y < SIZE; y++)
            for (int x = 0; x < SIZE; x++)
                if (!function[y][x] && (x + y) % 2 == MASK) modules[y][x] ^= true;
    }

    private static int[] reedSolomon(byte[] data) {
        int[] divisor = new int[ECC_CODEWORDS];
        divisor[ECC_CODEWORDS - 1] = 1;
        int root = 1;
        for (int i = 0; i < ECC_CODEWORDS; i++) {
            for (int j = 0; j < ECC_CODEWORDS; j++) {
                divisor[j] = multiply(divisor[j], root);
                if (j + 1 < ECC_CODEWORDS) divisor[j] ^= divisor[j + 1];
            }
            root = multiply(root, 0x02);
        }
        int[] remainder = new int[ECC_CODEWORDS];
        for (byte b : data) {
            int factor = (b ^ remainder[0]) & 0xFF;
            System.arraycopy(remainder, 1, remainder, 0, ECC_CODEWORDS - 1);
            remainder[ECC_CODEWORDS - 1] = 0;
            for (int i = 0; i < ECC_CODEWORDS; i++) remainder[i] ^= multiply(divisor[i], factor);
        }
        return remainder;
    }

    private static int multiply(int x, int y) {
        int z = 0;
        for (int i = 7; i >= 0; i--) {
            z = (z << 1) ^ ((z >>> 7) * 0x11D);
            z ^= ((y >>> i) & 1) * x;
        }
        return z;
    }

    private static boolean bit(int value, int index) { return ((value >>> index) & 1) != 0; }

    /** Big-endian bit buffer, only as large as a version 3 symbol needs. */
    private static final class Bits {
        private final byte[] data = new byte[DATA_CODEWORDS + 2];
        private int size;
        void append(int value, int length) {
            for (int i = length - 1; i >= 0; i--) {
                int index = size >>> 3;
                if ((value >>> i & 1) != 0) data[index] |= (byte) (0x80 >>> (size & 7));
                size++;
            }
        }
        int size() { return size; }
        int byteAt(int index) { return data[index] & 0xFF; }
    }
}
