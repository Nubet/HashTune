import { beforeEach, describe, expect, it, vi } from "vitest";
import { useRecordingPlayback } from "./use-recording-playback";

const mocks = vi.hoisted(() => ({
  cleanups: [] as (() => void)[],
  download: vi.fn<(id: string, signal: AbortSignal) => Promise<ArrayBuffer>>(),
  write: vi.fn<(bytes: Uint8Array) => void>(),
  removeFile: vi.fn(),
  setState: vi.fn(),
  player: {
    pause: vi.fn(),
    play: vi.fn(),
    replace: vi.fn(),
    seekTo: vi.fn(async () => {}),
  },
  audio: {
    playing: false,
    isLoaded: false,
    error: undefined,
    didJustFinish: false,
    currentTime: 0,
    duration: 12,
  },
}));

vi.mock("react", () => ({
  useCallback: (callback: () => void) => callback,
  useRef: (current: unknown) => ({ current }),
  useState: (initial: unknown) => [initial, mocks.setState],
  useEffect: (effect: () => () => void) => mocks.cleanups.push(effect()),
}));
vi.mock("expo-router", () => ({
  useFocusEffect: (effect: () => () => void) => mocks.cleanups.push(effect()),
}));
vi.mock("react-native", () => ({
  AppState: { addEventListener: () => ({ remove: vi.fn() }) },
}));
vi.mock("expo-audio", () => ({
  setAudioModeAsync: async () => {},
  useAudioPlayer: () => mocks.player,
  useAudioPlayerStatus: () => mocks.audio,
}));
vi.mock("../../lib/api/music-api", () => ({
  musicApi: { recording: mocks.download },
}));
vi.mock("expo-file-system", () => ({
  Paths: { cache: "file:///cache" },
  File: class {
    exists = false;
    readonly uri: string;
    constructor(directory: string, filename: string) {
      this.uri = `${directory}/${filename}`;
    }
    write(bytes: Uint8Array) {
      mocks.write(bytes);
      this.exists = true;
    }
    delete() {
      mocks.removeFile();
      this.exists = false;
    }
  },
}));

beforeEach(() => {
  vi.clearAllMocks();
  mocks.cleanups.length = 0;
  mocks.audio.playing = false;
  mocks.audio.isLoaded = false;
});

describe("recording playback", () => {
  it("plays a local audio file, reuses it, and deletes it on unmount", async () => {
    const bytes = new Uint8Array([0, 255, 16]);
    mocks.download.mockResolvedValue(bytes.buffer);
    const playback = useRecordingPlayback("sample-id");
    await playback.toggle();
    expect(mocks.download).toHaveBeenCalledOnce();
    expect(mocks.write).toHaveBeenCalledWith(bytes);
    expect(mocks.player.replace).toHaveBeenCalledWith({
      uri: expect.stringMatching(
        /^file:\/\/\/cache\/hashtune-recording-\d+\.m4a$/,
      ),
    });
    expect(mocks.player.play).toHaveBeenCalledOnce();
    await playback.toggle();
    expect(mocks.download).toHaveBeenCalledOnce();
    mocks.cleanups.forEach((cleanup) => cleanup());
    expect(mocks.removeFile).toHaveBeenCalledOnce();
  });

  it("never writes or plays a download that finishes after leaving history", async () => {
    let finish: (bytes: ArrayBuffer) => void = () => {};
    mocks.download.mockImplementation(
      () =>
        new Promise((resolve) => {
          finish = resolve;
        }),
    );
    const playback = useRecordingPlayback("sample-id");
    const playing = playback.toggle();
    await vi.waitFor(() => expect(mocks.download).toHaveBeenCalledOnce());
    mocks.cleanups.forEach((cleanup) => cleanup());
    expect(mocks.download.mock.calls[0]?.[1].aborted).toBe(true);
    finish(new Uint8Array([1]).buffer);
    await playing;
    expect(mocks.write).not.toHaveBeenCalled();
    expect(mocks.player.play).not.toHaveBeenCalled();
  });

  it("shows the download error instead of asking the player to decode it", async () => {
    const error = new Error("Recording not found");
    mocks.download.mockRejectedValueOnce(error);
    await useRecordingPlayback("sample-id").toggle();
    expect(mocks.setState).toHaveBeenLastCalledWith({ status: "error", error });
    expect(mocks.write).not.toHaveBeenCalled();
    expect(mocks.player.play).not.toHaveBeenCalled();
  });
});
