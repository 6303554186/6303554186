import { registerPlugin } from '@capacitor/core';
import type { PluginListenerHandle } from '@capacitor/core';

export interface NativeScreenCaptureStatus {
  status: 'starting' | 'started' | 'stopped' | 'denied' | 'error';
  message?: string;
}

export interface NativeScreenCaptureFrame {
  dataUrl: string;
  timestamp: number;
}

interface NativeScreenCapturePlugin {
  startCapture(): Promise<{ started: boolean; status: string }>;
  stopCapture(): Promise<void>;
  addListener(
    eventName: 'status',
    listener: (event: NativeScreenCaptureStatus) => void
  ): Promise<PluginListenerHandle>;
  addListener(
    eventName: 'frame',
    listener: (event: NativeScreenCaptureFrame) => void
  ): Promise<PluginListenerHandle>;
}

export const NativeScreenCapture = registerPlugin<NativeScreenCapturePlugin>('NativeScreenCapture');
