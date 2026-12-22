/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */
package org.touchhle.android;

import android.util.Xml;

import org.xmlpull.v1.XmlPullParser;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Minimal reader for the subset of XML and binary (bplist00) property lists used
 * in iOS app bundles (Info.plist), with no external dependencies.
 */
public final class PlistParser {
    private PlistParser() {
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parse(byte[] bytes) {
        if (bytes == null || bytes.length < 8) {
            return new HashMap<String, Object>();
        }
        try {
            if (bytes[0] == 'b' && bytes[1] == 'p' && bytes[2] == 'l'
                    && bytes[3] == 'i' && bytes[4] == 's' && bytes[5] == 't') {
                Object obj = new BinaryPlist(bytes).parseTop();
                if (obj instanceof Map) {
                    return (Map<String, Object>) obj;
                }
                return new HashMap<String, Object>();
            }
            return parseXml(bytes);
        } catch (Throwable t) {
            return new HashMap<String, Object>();
        }
    }

    // ---- XML plist ----

    private static Map<String, Object> parseXml(byte[] bytes) throws Exception {
        XmlPullParser parser = Xml.newPullParser();
        parser.setInput(new ByteArrayInputStream(bytes), null);
        int ev;
        String rootTag = null;
        while (true) {
            ev = parser.next();
            if (ev == XmlPullParser.END_DOCUMENT) {
                return new HashMap<String, Object>();
            }
            if (ev == XmlPullParser.START_TAG) {
                String name = parser.getName();
                if ("dict".equals(name) || "array".equals(name)) {
                    rootTag = name;
                    break;
                }
            }
        }
        Object obj = readValue(parser, rootTag);
        if (obj instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) obj;
            return map;
        }
        return new HashMap<String, Object>();
    }

    /** Parser is positioned on START_TAG of tag. Returns positioned on matching END_TAG. */
    private static Object readValue(XmlPullParser parser, String tag) throws Exception {
        if ("dict".equals(tag)) {
            Map<String, Object> map = new HashMap<String, Object>();
            String currentKey = null;
            while (true) {
                int ev = parser.next();
                if (ev == XmlPullParser.END_DOCUMENT) {
                    break;
                }
                if (ev == XmlPullParser.END_TAG) {
                    if ("dict".equals(parser.getName())) {
                        break;
                    }
                    continue;
                }
                if (ev == XmlPullParser.START_TAG) {
                    String child = parser.getName();
                    if ("key".equals(child)) {
                        currentKey = readText(parser, child).trim();
                    } else {
                        Object val = readValue(parser, child);
                        if (currentKey != null) {
                            map.put(currentKey, val);
                        }
                        currentKey = null;
                    }
                }
            }
            return map;
        }
        if ("array".equals(tag)) {
            List<Object> list = new ArrayList<Object>();
            while (true) {
                int ev = parser.next();
                if (ev == XmlPullParser.END_DOCUMENT) {
                    break;
                }
                if (ev == XmlPullParser.END_TAG) {
                    if ("array".equals(parser.getName())) {
                        break;
                    }
                    continue;
                }
                if (ev == XmlPullParser.START_TAG) {
                    list.add(readValue(parser, parser.getName()));
                }
            }
            return list;
        }
        String text = readText(parser, tag);
        if ("string".equals(tag) || "date".equals(tag) || "data".equals(tag)) {
            return text;
        }
        if ("true".equals(tag)) {
            return Boolean.TRUE;
        }
        if ("false".equals(tag)) {
            return Boolean.FALSE;
        }
        if ("integer".equals(tag)) {
            try {
                return Long.valueOf(text.trim());
            } catch (NumberFormatException e) {
                return Long.valueOf(0L);
            }
        }
        if ("real".equals(tag)) {
            try {
                return Double.valueOf(text.trim());
            } catch (NumberFormatException e) {
                return Double.valueOf(0.0);
            }
        }
        return text;
    }

    /** Parser is positioned on START_TAG of tag. Returns positioned on matching END_TAG. */
    private static String readText(XmlPullParser parser, String tag) throws Exception {
        StringBuilder sb = new StringBuilder();
        int depth = 0;
        while (true) {
            int ev = parser.next();
            if (ev == XmlPullParser.END_DOCUMENT) {
                break;
            }
            if (ev == XmlPullParser.TEXT || ev == XmlPullParser.CDSECT) {
                String s = parser.getText();
                if (s != null) {
                    sb.append(s);
                }
            } else if (ev == XmlPullParser.START_TAG) {
                depth++;
            } else if (ev == XmlPullParser.END_TAG) {
                if (depth == 0 && tag.equals(parser.getName())) {
                    break;
                }
                if (depth > 0) {
                    depth--;
                }
            }
        }
        return sb.toString();
    }

    // ---- Binary plist (bplist00) ----

    private static final class BinaryPlist {
        private final byte[] data;
        private final int offsetSize;
        private final int refSize;
        private final int numObjects;
        private final long topObject;
        private final long offsetTableOffset;
        private final int[] offsets;
        private final Object[] cache;
        private final boolean[] cached;

        BinaryPlist(byte[] data) {
            this.data = data;
            int len = data.length;
            this.offsetSize = data[len - 26] & 0xFF;
            this.refSize = data[len - 25] & 0xFF;
            long num = readUInt(len - 24, 8);
            long top = readUInt(len - 16, 8);
            long offTable = readUInt(len - 8, 8);
            if (num <= 0 || num > 2000000 || offsetSize < 1 || offsetSize > 8
                    || refSize < 1 || refSize > 8 || offTable < 0 || offTable >= len) {
                throw new IllegalArgumentException("Bad binary plist trailer");
            }
            this.numObjects = (int) num;
            this.topObject = top;
            this.offsetTableOffset = offTable;
            this.offsets = new int[this.numObjects];
            for (int i = 0; i < this.numObjects; i++) {
                long o = readUInt((int) (offTable + (long) i * offsetSize), offsetSize);
                if (o < 0 || o >= len) {
                    throw new IllegalArgumentException("Bad binary plist offset");
                }
                this.offsets[i] = (int) o;
            }
            this.cache = new Object[this.numObjects];
            this.cached = new boolean[this.numObjects];
        }

        Object parseTop() {
            return parseObjectImpl((int) topObject, 0);
        }

        private long readUInt(int pos, int count) {
            long v = 0;
            int c = Math.min(count, 8);
            for (int i = 0; i < c; i++) {
                v = (v << 8) | (data[pos + i] & 0xFFL);
            }
            return v;
        }

        private Object parseObjectImpl(int objIndex, int depth) {
            if (objIndex < 0 || objIndex >= numObjects || depth > 64) {
                return null;
            }
            if (cached[objIndex]) {
                return cache[objIndex];
            }
            int pos = offsets[objIndex];
            int marker = data[pos] & 0xFF;
            int type = marker & 0xF0;
            int info = marker & 0x0F;
            Object result = null;

            if (type == 0x00) {
                if (info == 0x09) {
                    result = Boolean.TRUE;
                } else if (info == 0x08) {
                    result = Boolean.FALSE;
                } else {
                    result = null;
                }
                cached[objIndex] = true;
                cache[objIndex] = result;
                return result;
            }
            if (type == 0x10) {
                int size = 1 << info;
                result = Long.valueOf(readUInt(pos + 1, size));
            } else if (type == 0x20) {
                if (info == 2) {
                    result = Double.valueOf(Float.intBitsToFloat((int) readUInt(pos + 1, 4)));
                } else {
                    result = Double.valueOf(Double.longBitsToDouble(readUInt(pos + 1, 8)));
                }
            } else if (type == 0x50 || type == 0x60) {
                int[] lenAndNext = readLength(info, pos + 1);
                int count = lenAndNext[0];
                int dataPos = lenAndNext[1];
                if (count >= 0 && count < 10000000) {
                    try {
                        if (type == 0x50) {
                            result = new String(data, dataPos, count, StandardCharsets.ISO_8859_1);
                        } else {
                            result = new String(data, dataPos, count * 2, StandardCharsets.UTF_16BE);
                        }
                    } catch (Throwable t) {
                        result = "";
                    }
                } else {
                    result = "";
                }
            } else if (type == 0x40) {
                int[] lenAndNext = readLength(info, pos + 1);
                int count = lenAndNext[0];
                int dataPos = lenAndNext[1];
                if (count > 0 && count < 10000000 && dataPos + count <= data.length) {
                    result = Arrays.copyOfRange(data, dataPos, dataPos + count);
                } else {
                    result = new byte[0];
                }
            } else if (type == 0xA0) {
                int[] lenAndNext = readLength(info, pos + 1);
                int count = lenAndNext[0];
                int dataPos = lenAndNext[1];
                List<Object> list = new ArrayList<Object>();
                if (count > 0 && count < 1000000 && dataPos + (long) count * refSize <= data.length) {
                    for (int i = 0; i < count; i++) {
                        int ref = (int) readUInt(dataPos + i * refSize, refSize);
                        list.add(parseObjectImpl(ref, depth + 1));
                    }
                }
                result = list;
            } else if (type == 0xD0) {
                int[] lenAndNext = readLength(info, pos + 1);
                int count = lenAndNext[0];
                int dataPos = lenAndNext[1];
                Map<String, Object> map = new HashMap<String, Object>();
                if (count > 0 && count < 1000000 && dataPos + (long) count * 2L * refSize <= data.length) {
                    for (int i = 0; i < count; i++) {
                        int keyRef = (int) readUInt(dataPos + i * refSize, refSize);
                        int valRef = (int) readUInt(dataPos + (count + i) * refSize, refSize);
                        Object keyObj = parseObjectImpl(keyRef, depth + 1);
                        Object valObj = parseObjectImpl(valRef, depth + 1);
                        if (keyObj != null) {
                            map.put(String.valueOf(keyObj), valObj);
                        }
                    }
                }
                result = map;
            }

            cached[objIndex] = true;
            cache[objIndex] = result;
            return result;
        }

        private int[] readLength(int info, int posAfterMarker) {
            if (info != 0x0F) {
                return new int[]{info, posAfterMarker};
            }
            // At posAfterMarker there is an int object (0x1n) holding the length.
            if (posAfterMarker >= data.length) {
                return new int[]{0, posAfterMarker};
            }
            int m = data[posAfterMarker] & 0xFF;
            if ((m & 0xF0) != 0x10) {
                return new int[]{0, posAfterMarker};
            }
            int size = 1 << (m & 0x0F);
            int count = (int) readUInt(posAfterMarker + 1, size);
            return new int[]{count, posAfterMarker + 1 + size};
        }
    }
}
