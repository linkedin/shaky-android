/**
 * Copyright (C) 2016 LinkedIn Corp.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.linkedin.android.shaky;

import android.graphics.Bitmap;
import android.view.View;
import android.view.Window;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@RunWith(RobolectricTestRunner.class)
public class UtilsShould {

    @Test
    public void notCaptureAViewWithNoSize() {
        View view = mock(View.class);
        when(view.getWidth()).thenReturn(0);
        when(view.getHeight()).thenReturn(1920);

        assertNull(Utils.capture(view, mock(Window.class)));
    }

    @Test
    public void reportNothingWhenAsyncCapturingAViewWithNoSize() {
        View view = mock(View.class);
        when(view.getWidth()).thenReturn(1080);
        when(view.getHeight()).thenReturn(0);
        int[] callbackCount = {0};

        Utils.captureAsync(view, mock(Window.class), (Bitmap bitmap) -> {
            callbackCount[0]++;
            assertNull(bitmap);
        });

        assertEquals(1, callbackCount[0]);
    }
}
