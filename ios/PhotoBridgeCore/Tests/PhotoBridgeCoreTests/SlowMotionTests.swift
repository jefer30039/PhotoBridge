import AVFoundation
import Testing
@testable import PhotoBridgeCore

/// Con un video de 1 s a 240 fps que se ve lento, 8 veces, entre 0,25 y 0,75 s: dura 4,5 s.
struct SlowMotionTests {
    let source = Bundle.module.url(forResource: "240fps", withExtension: "mov")!

    /// Como lo entrega PhotoKit.
    func composition(slow: Bool = true) async throws -> AVComposition {
        let composition = AVMutableComposition()
        let asset = AVURLAsset(url: source)
        let track = try #require(try await asset.loadTracks(withMediaType: .video).first)
        let copy = try #require(composition.addMutableTrack(withMediaType: .video, preferredTrackID: kCMPersistentTrackID_Invalid))
        try copy.insertTimeRange(range(0, 1), of: track, at: .zero)
        if slow { copy.scaleTimeRange(range(0.25, 0.75), toDuration: time(4)) }
        return composition
    }

    func time(_ seconds: Double) -> CMTime { CMTime(seconds: seconds, preferredTimescale: 24_000) }
    func range(_ start: Double, _ end: Double) -> CMTimeRange { CMTimeRange(start: time(start), end: time(end)) }

    @Test func readsTheSlowPart() async throws {
        let timeline = try #require(try await SlowMotion.timeline(of: composition()))
        #expect(!timeline.usesRender)
        #expect(timeline.pieces.count == 3)
        for (original, seen) in [(0.1, 0.1), (0.5, 2.25), (0.75, 4.25), (0.9, 4.4), (1.1, 4.6)] {
            #expect(abs(SlowMotion.shown(time(original), in: timeline.pieces).seconds - seen) < 0.01)
        }
        #expect(try await SlowMotion.timeline(of: composition(slow: false)) == nil)
    }

    @Test func writesTheSlowPartWithoutLosingFrames() async throws {
        let timeline = try #require(try await SlowMotion.timeline(of: composition()))
        let output = URL.temporaryDirectory.appending(path: UUID().uuidString + ".mov")
        defer { try? FileManager.default.removeItem(at: output) }
        let clock = ContinuousClock()
        print("DIAG escribir", try await clock.measure { try await SlowMotion.write(source, pieces: timeline.pieces, to: output) })
        print("DIAG tramos", timeline.pieces.map { [$0.source.start.seconds, $0.source.end.seconds, $0.target.start.seconds, $0.target.end.seconds] })
        for url in [source, output] {
            let asset = AVURLAsset(url: url)
            print("DIAG metadatos", try await asset.load(.metadata).map { "\($0.identifier?.rawValue ?? "-")=\(String(describing: $0.value))" })
            print("DIAG formatos", try await asset.load(.availableMetadataFormats))
        }

        let result = AVURLAsset(url: output)
        let video = try #require(try await result.loadTracks(withMediaType: .video).first)
        let audio = try #require(try await result.loadTracks(withMediaType: .audio).first)
        #expect(abs(try await video.load(.timeRange).duration.seconds - 4.5) < 0.05)
        #expect(abs(try await audio.load(.timeRange).duration.seconds - 4.5) < 0.1)

        let original = try await frames(of: AVURLAsset(url: source)), written = try await frames(of: result)
        print("DIAG original", original.map(\.seconds))
        print("DIAG escrito", written.map(\.seconds))
        #expect(original.count == 240)
        #expect(written.count == 240)
        for index in original.indices {
            let expected = SlowMotion.shown(time(original[index].seconds), in: timeline.pieces).seconds
            #expect(abs(written[index].seconds - expected) < 0.001)
        }

        let metadata = try await result.load(.metadata).compactMap { $0.identifier?.rawValue }
        #expect(metadata.contains { $0.contains("location") })
        #expect(!metadata.contains { $0.contains("playback-intent") })
    }

    private func frames(of asset: AVURLAsset) async throws -> [CMTime] {
        let track = try #require(try await asset.loadTracks(withMediaType: .video).first)
        let reader = try AVAssetReader(asset: asset)
        // Descomprimidos: así también se comprueba que se puede ver.
        let output = AVAssetReaderTrackOutput(
            track: track, outputSettings: [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA])
        reader.add(output)
        reader.startReading()
        var times: [CMTime] = []
        while let sample = output.copyNextSampleBuffer() {
            if sample.numSamples > 0 { times.append(sample.presentationTimeStamp) }
        }
        #expect(reader.status == .completed)
        return times
    }
}
