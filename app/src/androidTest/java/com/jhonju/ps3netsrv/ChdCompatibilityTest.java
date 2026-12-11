package com.jhonju.ps3netsrv;

import android.app.Instrumentation;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import com.jhonju.ps3netsrv.server.io.FileCustom;
import com.jhonju.ps3netsrv.server.io.chd.ChdFile;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Locale;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

@RunWith(AndroidJUnit4.class)
public class ChdCompatibilityTest {
    // Created with MAME chdman 0.289 from synthetic DVD sectors and a two-track MODE2/2352 + AUDIO CD.
    private static final String CD_SHA256 = "efb00f7868df219be7b96d4a4345c1f4ed86abdf53d77195e27cd08c242e02cb";
    private static final String DVD_SHA256 = "54e1e29fc5a8b7aafe572bfb7610ff90425a8527466c4805698bd83bfd6531c2";

    @Test
    public void decodesChdCodecsOnAndroid() throws Exception {
        for (String codec : new String[] {"cdlz", "cdzl", "cdfl"}) {
            assertImage("cd-" + codec, 40 * 2352, CD_SHA256);
        }
        for (String codec : new String[] {"lzma", "zlib", "huff", "flac", "none"}) {
            assertImage("dvd-" + codec, 299 * 2048, DVD_SHA256);
        }
    }

    private void assertImage(String fixture, int length, String digest) throws Exception {
        Instrumentation test = InstrumentationRegistry.getInstrumentation();
        File file = File.createTempFile(fixture, ".chd", test.getTargetContext().getCacheDir());
        try {
            byte[] buffer = new byte[8192];
            try (InputStream input = test.getContext().getAssets().open("chd/" + fixture + ".chd");
                 FileOutputStream output = new FileOutputStream(file)) {
                int count;
                while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            }
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            try (FileCustom source = FileCustom.openMetadata(file); ChdFile chd = ChdFile.open(source)) {
                assertEquals(fixture, length, chd.length());
                long position = 0;
                int count;
                while ((count = chd.read(buffer, position)) != -1) {
                    assertTrue(count > 0);
                    sha.update(buffer, 0, count);
                    position += count;
                }
                assertEquals(fixture, length, position);
            }
            StringBuilder hex = new StringBuilder();
            for (byte value : sha.digest()) hex.append(String.format(Locale.US, "%02x", value & 0xff));
            assertEquals(fixture, digest, hex.toString());
        } finally {
            assertTrue(file.delete());
        }
    }
}
