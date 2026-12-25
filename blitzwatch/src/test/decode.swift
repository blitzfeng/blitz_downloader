// 只读取 JVM 测试发布的合成副本，记录主机实际解码的帧数。
import AVFoundation
import Foundation

let url = URL(fileURLWithPath: "blitzwatch/build/offline-test/published.mp4")
let asset = AVURLAsset(url: url)
let track = try await asset.loadTracks(withMediaType: .video).first!
let reader = try AVAssetReader(asset: asset)
let output = AVAssetReaderTrackOutput(track: track, outputSettings: [
    kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA
])
reader.add(output)
guard reader.startReading() else { print(reader.error as Any); exit(1) }
var frames = 0
while let sample = output.copyNextSampleBuffer() {
    precondition(CMSampleBufferGetImageBuffer(sample) != nil)
    frames += 1
}
precondition(reader.status == .completed && frames > 0)
print("合成离线副本解码成功，帧数 \(frames)")
