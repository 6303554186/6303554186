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

export interface NativeCameraServiceStatus {
  status: 'started' | 'stop_requested' | 'task_removed' | 'error';
}

interface NativeScreenCapturePlugin {
  requestCameraNotificationPermission(): Promise<{ granted: boolean }>;
  startCameraService(): Promise<void>;
  stopCameraService(): Promise<void>;
  startCapture(): Promise<{ started: boolean; status: string }>;
  stopCapture(): Promise<void>;
  addListener(
    eventName: 'cameraStatus',
    listener: (event: NativeCameraServiceStatus) => void
  ): Promise<PluginListenerHandle>;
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
