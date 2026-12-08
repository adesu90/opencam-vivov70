package net.sourceforge.opencamera.preview;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * Rewrites the colour description (colour_primaries / transfer_characteristics / matrix_coefficients)
 * inside the VUI of H.264 / HEVC sequence parameter sets.
 *
 * Some hardware encoders (seen on Qualcomm SM7750) ignore KEY_COLOR_STANDARD and write BT.601 into
 * the bitstream VUI while the MP4 'colr' box says BT.709. Players read the container (BT.709) while
 * gallery thumbnailers read the bitstream (BT.601), so the same video looks more saturated / shifted
 * in thumbnails. Patching the VUI makes both agree, without re-encoding.
 *
 * Only an existing colour description is overwritten (same bit length); if the SPS has none, or the
 * SPS cannot be parsed, the data is returned unchanged.
 */
final class VideoColorVuiPatcher {
    private VideoColorVuiPatcher() {
    }

    /** Patches every SPS NAL in an Annex-B buffer (start-code delimited, e.g. csd-0). */
    static byte[] patchAnnexB(byte[] in, boolean hevc, int primaries, int transfer, int matrix) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length + 8);
        boolean changed = false;
        int i = findStart(in, 0);
        if (i < 0) {
            return in;
        }
        out.write(in, 0, i);
        while (i >= 0) {
            int scLen = (in[i + 2] == 1) ? 3 : 4;
            int nalStart = i + scLen;
            int next = findStart(in, nalStart);
            int nalEnd = next < 0 ? in.length : next;
            // trailing zero bytes belong to the next start code (zero_byte), keep them as-is
            byte[] nal = new byte[nalEnd - nalStart];
            System.arraycopy(in, nalStart, nal, 0, nal.length);
            byte[] patched = isSps(nal, hevc) ? patchSpsNal(nal, hevc, primaries, transfer, matrix) : null;
            out.write(in, i, scLen);
            if (patched != null) {
                out.write(patched, 0, patched.length);
                changed = true;
            } else {
                out.write(nal, 0, nal.length);
            }
            i = next;
        }
        return changed ? out.toByteArray() : in;
    }

    static ByteBuffer patchAnnexB(ByteBuffer buf, boolean hevc, int primaries, int transfer, int matrix) {
        ByteBuffer dup = buf.duplicate();
        dup.position(0);
        byte[] a = new byte[dup.remaining()];
        dup.get(a);
        byte[] p = patchAnnexB(a, hevc, primaries, transfer, matrix);
        return p == a ? buf : ByteBuffer.wrap(p);
    }

    /** True if an Annex-B buffer contains at least one SPS NAL. */
    static boolean containsSps(ByteBuffer buf, int offset, int size, boolean hevc) {
        int end = offset + size;
        for (int i = offset; i + 4 < end; ++i) {
            if (buf.get(i) == 0 && buf.get(i + 1) == 0 && buf.get(i + 2) == 1) {
                int h = buf.get(i + 3) & 0xff;
                if (hevc ? ((h >> 1) & 0x3f) == 33 : (h & 0x1f) == 7) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isSps(byte[] nal, boolean hevc) {
        if (nal.length < 4) {
            return false;
        }
        int h = nal[0] & 0xff;
        return hevc ? ((h >> 1) & 0x3f) == 33 : (h & 0x1f) == 7;
    }

    private static int findStart(byte[] a, int from) {
        for (int i = from; i + 2 < a.length; ++i) {
            if (a[i] == 0 && a[i + 1] == 0) {
                if (a[i + 2] == 1) {
                    return i;
                }
                if (a[i + 2] == 0 && i + 3 < a.length && a[i + 3] == 1) {
                    return i;
                }
            }
        }
        return -1;
    }

    /** Returns the patched NAL (header included), or null if not patchable / unchanged. */
    static byte[] patchSpsNal(byte[] nal, boolean hevc, int primaries, int transfer, int matrix) {
        try {
            byte[] rbsp = unescape(nal);
            BitReader br = new BitReader(rbsp);
            int pos = hevc ? locateHevc(br) : locateAvc(br);
            if (pos < 0) {
                return null;
            }
            int oldP = getBits(rbsp, pos, 8);
            int oldT = getBits(rbsp, pos + 8, 8);
            int oldM = getBits(rbsp, pos + 16, 8);
            if (oldP == primaries && oldT == transfer && oldM == matrix) {
                return null;
            }
            setBits(rbsp, pos, 8, primaries);
            setBits(rbsp, pos + 8, 8, transfer);
            setBits(rbsp, pos + 16, 8, matrix);
            return escape(rbsp);
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ---- HEVC SPS -> bit position of colour_primaries (in RBSP incl. 2-byte NAL header), or -1
    private static int locateHevc(BitReader b) {
        b.skip(16); // nal header
        b.skip(4);
        int maxSubLayersMinus1 = b.u(3);
        b.skip(1);
        // profile_tier_level(1, maxSubLayersMinus1)
        b.skip(88);
        b.skip(8); // general_level_idc
        boolean[] subProf = new boolean[8];
        boolean[] subLevel = new boolean[8];
        for (int i = 0; i < maxSubLayersMinus1; ++i) {
            subProf[i] = b.u(1) == 1;
            subLevel[i] = b.u(1) == 1;
        }
        if (maxSubLayersMinus1 > 0) {
            for (int i = maxSubLayersMinus1; i < 8; ++i) {
                b.skip(2);
            }
        }
        for (int i = 0; i < maxSubLayersMinus1; ++i) {
            if (subProf[i]) b.skip(88);
            if (subLevel[i]) b.skip(8);
        }
        b.ue(); // sps_seq_parameter_set_id
        int chroma = b.ue();
        if (chroma == 3) b.skip(1);
        b.ue();
        b.ue(); // width, height
        if (b.u(1) == 1) {
            b.ue(); b.ue(); b.ue(); b.ue();
        }
        b.ue();
        b.ue(); // bit depths
        int log2MaxPocLsb = b.ue() + 4;
        boolean subOrd = b.u(1) == 1;
        for (int i = subOrd ? 0 : maxSubLayersMinus1; i <= maxSubLayersMinus1; ++i) {
            b.ue(); b.ue(); b.ue();
        }
        for (int i = 0; i < 6; ++i) b.ue();
        if (b.u(1) == 1) { // scaling_list_enabled_flag
            if (b.u(1) == 1) { // sps_scaling_list_data_present_flag
                for (int sizeId = 0; sizeId < 4; ++sizeId) {
                    for (int matrixId = 0; matrixId < 6; matrixId += (sizeId == 3) ? 3 : 1) {
                        if (b.u(1) == 0) {
                            b.ue();
                        } else {
                            int coefNum = Math.min(64, 1 << (4 + (sizeId << 1)));
                            if (sizeId > 1) b.ue(); // se
                            for (int k = 0; k < coefNum; ++k) b.ue(); // se
                        }
                    }
                }
            }
        }
        b.skip(2); // amp, sao
        if (b.u(1) == 1) { // pcm
            b.skip(8);
            b.ue(); b.ue();
            b.skip(1);
        }
        int numSets = b.ue();
        if (numSets > 64) return -1;
        int[] numDeltaPocs = new int[numSets];
        for (int idx = 0; idx < numSets; ++idx) {
            boolean interPred = idx != 0 && b.u(1) == 1;
            if (interPred) {
                b.skip(1);
                b.ue();
                int ref = numDeltaPocs[idx - 1];
                int n = 0;
                for (int j = 0; j <= ref; ++j) {
                    boolean used = b.u(1) == 1;
                    boolean useDelta = used || b.u(1) == 1;
                    if (useDelta) n++;
                }
                numDeltaPocs[idx] = n;
            } else {
                int neg = b.ue();
                int pos = b.ue();
                if (neg > 16 || pos > 16) return -1;
                for (int k = 0; k < neg + pos; ++k) {
                    b.ue();
                    b.skip(1);
                }
                numDeltaPocs[idx] = neg + pos;
            }
        }
        if (b.u(1) == 1) { // long_term_ref_pics_present
            int n = b.ue();
            for (int k = 0; k < n; ++k) {
                b.skip(log2MaxPocLsb);
                b.skip(1);
            }
        }
        b.skip(2); // temporal mvp, strong intra smoothing
        if (b.u(1) == 0) return -1; // no VUI
        return locateVuiColour(b);
    }

    // ---- H.264 SPS
    private static int locateAvc(BitReader b) {
        b.skip(8); // nal header
        int profile = b.u(8);
        b.skip(16);
        b.ue();
        if (profile == 100 || profile == 110 || profile == 122 || profile == 244 || profile == 44
                || profile == 83 || profile == 86 || profile == 118 || profile == 128 || profile == 138
                || profile == 139 || profile == 134 || profile == 135) {
            int chroma = b.ue();
            if (chroma == 3) b.skip(1);
            b.ue();
            b.ue();
            b.skip(1);
            if (b.u(1) == 1) {
                int lists = (chroma != 3) ? 8 : 12;
                for (int i = 0; i < lists; ++i) {
                    if (b.u(1) == 1) {
                        int size = i < 6 ? 16 : 64;
                        int last = 8, next = 8;
                        for (int j = 0; j < size; ++j) {
                            if (next != 0) {
                                int delta = b.se();
                                next = (last + delta + 256) % 256;
                            }
                            last = (next == 0) ? last : next;
                        }
                    }
                }
            }
        }
        b.ue(); // log2_max_frame_num
        int pocType = b.ue();
        if (pocType == 0) {
            b.ue();
        } else if (pocType == 1) {
            b.skip(1);
            b.se();
            b.se();
            int n = b.ue();
            for (int i = 0; i < n; ++i) b.se();
        }
        b.ue();
        b.skip(1);
        b.ue();
        b.ue();
        if (b.u(1) == 0) b.skip(1);
        b.skip(1);
        if (b.u(1) == 1) {
            b.ue(); b.ue(); b.ue(); b.ue();
        }
        if (b.u(1) == 0) return -1;
        return locateVuiColour(b);
    }

    // common VUI prefix for H.264 and HEVC
    private static int locateVuiColour(BitReader b) {
        if (b.u(1) == 1) {
            if (b.u(8) == 255) b.skip(32);
        }
        if (b.u(1) == 1) b.skip(1);
        if (b.u(1) == 0) return -1; // video_signal_type_present
        b.skip(3); // video_format
        b.skip(1); // full range
        if (b.u(1) == 0) return -1; // colour_description_present
        int pos = b.pos;
        if (pos + 24 > b.data.length * 8) return -1;
        return pos;
    }

    // ---- bit helpers
    private static final class BitReader {
        final byte[] data;
        int pos;

        BitReader(byte[] d) {
            data = d;
        }

        int u(int n) {
            int v = 0;
            for (int i = 0; i < n; ++i) {
                if (pos >= data.length * 8) throw new IllegalStateException("eof");
                v = (v << 1) | ((data[pos >> 3] >> (7 - (pos & 7))) & 1);
                pos++;
            }
            return v;
        }

        void skip(int n) {
            pos += n;
            if (pos > data.length * 8) throw new IllegalStateException("eof");
        }

        int ue() {
            int zeros = 0;
            while (u(1) == 0) {
                if (++zeros > 31) throw new IllegalStateException("bad ue");
            }
            return zeros == 0 ? 0 : ((1 << zeros) - 1 + u(zeros));
        }

        int se() {
            int k = ue();
            return (k & 1) == 1 ? (k + 1) / 2 : -(k / 2);
        }
    }

    private static int getBits(byte[] a, int pos, int n) {
        int v = 0;
        for (int i = 0; i < n; ++i, ++pos) {
            v = (v << 1) | ((a[pos >> 3] >> (7 - (pos & 7))) & 1);
        }
        return v;
    }

    private static void setBits(byte[] a, int pos, int n, int v) {
        for (int i = n - 1; i >= 0; --i, ++pos) {
            int bit = (v >> i) & 1;
            int m = 1 << (7 - (pos & 7));
            a[pos >> 3] = (byte) (bit == 1 ? (a[pos >> 3] | m) : (a[pos >> 3] & ~m));
        }
    }

    private static byte[] unescape(byte[] nal) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(nal.length);
        int zeros = 0;
        for (byte x : nal) {
            if (zeros >= 2 && x == 3) {
                zeros = 0;
                continue;
            }
            o.write(x);
            zeros = (x == 0) ? zeros + 1 : 0;
        }
        return o.toByteArray();
    }

    private static byte[] escape(byte[] rbsp) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(rbsp.length + 8);
        int zeros = 0;
        for (byte x : rbsp) {
            if (zeros >= 2 && (x & 0xff) <= 3) {
                o.write(3);
                zeros = 0;
            }
            o.write(x);
            zeros = (x == 0) ? zeros + 1 : 0;
        }
        return o.toByteArray();
    }
}
