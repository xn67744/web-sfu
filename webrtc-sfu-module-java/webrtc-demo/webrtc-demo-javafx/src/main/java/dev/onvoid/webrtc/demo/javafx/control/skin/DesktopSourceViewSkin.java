/*
 * Copyright 2019 Alex Andres
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.onvoid.webrtc.demo.javafx.control.skin;

import static java.util.Objects.isNull;

import dev.onvoid.webrtc.demo.javafx.control.DesktopSourceView;
import dev.onvoid.webrtc.demo.javafx.util.FxUtils;
import dev.onvoid.webrtc.media.FourCC;
import dev.onvoid.webrtc.media.video.VideoBufferConverter;
import dev.onvoid.webrtc.media.video.VideoFrame;
import dev.onvoid.webrtc.media.video.VideoFrameBuffer;

import java.nio.ByteBuffer;

import javafx.scene.control.SkinBase;
import javafx.scene.control.Tooltip;
import javafx.scene.image.ImageView;
import javafx.scene.image.PixelBuffer;
import javafx.scene.image.WritableImage;
import javafx.scene.image.WritablePixelFormat;
import javafx.scene.layout.StackPane;

public class DesktopSourceViewSkin extends SkinBase<DesktopSourceView> {

	private ImageView imageView;

	private PixelBuffer<ByteBuffer> pixelBuffer;

	private ByteBuffer byteBuffer;


	public DesktopSourceViewSkin(DesktopSourceView control) {
		super(control);

		initLayout(control);
	}

	@Override
	public void dispose() {
		getSkinnable().setGraphic(null);

		super.dispose();
	}

	/** 0.20.0: desktop capture callback delivers VideoFrame. */
	public void setDesktopFrame(VideoFrame frame) {
		if (frame == null || frame.buffer == null) {
			return;
		}
		VideoFrameBuffer buffer = frame.buffer;
		int width = buffer.getWidth();
		int height = buffer.getHeight();

		if (isNull(pixelBuffer) || pixelBuffer.getWidth() != width || pixelBuffer.getHeight() != height) {
			byteBuffer = ByteBuffer.allocate(width * height * 4);
			pixelBuffer = new PixelBuffer<>(width, height, byteBuffer, WritablePixelFormat.getByteBgraPreInstance());

			imageView.setImage(new WritableImage(pixelBuffer));
		}

		try {
			VideoBufferConverter.convertFromI420(buffer, byteBuffer, FourCC.ARGB);
		}
		catch (Exception e) {
			e.printStackTrace();
		}

		FxUtils.invoke(() -> pixelBuffer.updateBuffer(pixBuffer -> null));
	}

	private void initLayout(DesktopSourceView control) {
		StackPane imagePane = new StackPane();
		imagePane.getStyleClass().add("image-pane");

		imageView = new ImageView();
		imageView.setSmooth(false);
		imageView.setCache(false);
		imageView.setPreserveRatio(true);
		imageView.fitWidthProperty().bind(imagePane.widthProperty());
		imageView.fitHeightProperty().bind(imagePane.heightProperty());

		Tooltip textTooltip = new Tooltip();
		textTooltip.textProperty().bind(control.textProperty());

		imagePane.getChildren().add(imageView);

		control.setGraphic(imagePane);
		control.setTooltip(textTooltip);
	}
}
