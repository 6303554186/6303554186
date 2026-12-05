export interface MediaPipelineOptions {
  mode: 'camera' | 'audio' | 'screen';
  cameraFacing?: 'front' | 'back' | 'user' | 'environment' | string;
  existingStream?: MediaStream;
  isCleanedUp: () => boolean;
  onStatusChange?: (status: string) => void;
  onError?: (err: Error) => void;
  onStream?: (stream: MediaStream) => void | Promise<void>;
  onLocalStream?: (stream: MediaStream) => void | Promise<void>;
}

export const acquireAndConfigureMediaStream = async (
  peer: RTCPeerConnection,
  options: MediaPipelineOptions
): Promise<{ stream: MediaStream | null }> => {
  const mode = options.mode;
  let localStream: MediaStream | null = null;

  if (mode === 'screen') {
    if (options.existingStream) {
      localStream = options.existingStream;
    } else {
      options.onStatusChange?.('Requesting screen sharing access…');
      const screenVideoConstraints: MediaTrackConstraints = {
        width: { ideal: 1280, max: 1280 },
        height: { ideal: 720, max: 720 },
        frameRate: { ideal: 15, max: 20 },
      };
      try {
        if (!(navigator.mediaDevices as any)?.getDisplayMedia) {
          throw new Error('Screen sharing is not supported in this browser.');
        }
        try {
          localStream = await (navigator.mediaDevices as any).getDisplayMedia({
            video: screenVideoConstraints,
            audio: true,
          });
        } catch {
          localStream = await (navigator.mediaDevices as any).getDisplayMedia({
            video: screenVideoConstraints,
            audio: false,
          });
        }
      } catch (screenErr: any) {
        const msg =
          screenErr?.message?.includes('Permission') || screenErr?.name === 'NotAllowedError'
            ? 'Permission denied'
            : (screenErr?.message || 'Screen sharing is not supported in this browser.');
        const err = new Error(msg);
        options.onError?.(err);
        throw err;
      }
    }
  } else {
    options.onStatusChange?.(
      mode === 'audio' ? 'Requesting microphone access…' : 'Requesting camera & mic access…'
    );
    const facingIdeal =
      options.cameraFacing === 'front' || options.cameraFacing === 'user'
        ? 'user'
        : 'environment';
    try {
      localStream = await navigator.mediaDevices.getUserMedia({
        video:
          mode === 'camera'
            ? {
                facingMode: { ideal: facingIdeal },
              width: { ideal: 480, max: 640 },
              height: { ideal: 360, max: 480 },
              frameRate: { ideal: 15, max: 20 },
              }
            : false,
        audio: true,
      });
    } catch (mediaErr: any) {
      const msg =
        mediaErr?.message?.includes('Permission') || mediaErr?.name === 'NotAllowedError'
          ? 'Permission denied'
          : (mediaErr?.message || 'Camera or microphone permission denied.');
      const err = new Error(msg);
      options.onError?.(err);
      throw err;
    }
  }

  if (options.isCleanedUp() || !localStream) {
    if (!options.existingStream) localStream?.getTracks().forEach((t) => t.stop());
    return { stream: null };
  }

  const streamToUse: MediaStream = localStream;

  try {
    if (options.onLocalStream) {
      await options.onLocalStream(streamToUse);
    } else {
      await options.onStream?.(streamToUse);
    }
  } catch (error) {
    if (!options.existingStream) streamToUse.getTracks().forEach((track) => track.stop());
    throw error;
  }

  for (const track of streamToUse.getTracks()) {
    if (track.kind === 'video' && mode === 'camera' && track.applyConstraints) {
      try {
        await track.applyConstraints({
          advanced: [
            { focusMode: 'continuous' } as any,
            { videoStabilizationMode: 'continuous' } as any,
          ],
        });
      } catch {
        // Ignore unsupported focus or stabilization constraints.
      }
    }

    const sender = peer.addTrack(track, streamToUse);
    if (track.kind === 'video' && (mode === 'camera' || mode === 'screen') && sender.getParameters) {
      try {
        const params = sender.getParameters();
        if (!params.encodings || params.encodings.length === 0) {
          params.encodings = [{}];
        }
        if (mode === 'camera') {
          params.encodings[0].maxBitrate = 250_000;
          (params as any).degradationPreference = 'balanced';
        } else {
          params.encodings[0].maxBitrate = 1_000_000;
          (params as any).degradationPreference = 'maintain-framerate';
        }
        await sender.setParameters(params);
      } catch {
        // ignore unsupported browser encoder params
      }
    }
  }

  return { stream: streamToUse };
};
