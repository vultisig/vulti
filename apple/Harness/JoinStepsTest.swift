// The joining screens' steps (docs/APP-UI.md "Joining"): one per device,
// in order, the first not joined under way. No devices, no network.
import Foundation

enum JoinStepsTest {
    static func run() {
        print("-- join steps")
        typealias S = JoinProgress.Step
        let start = JoinProgress(joined: [1: "Mac"])
        check(start.steps == [S(title: "Mac", detail: "Joined", state: .done),
                              S(title: "Second device", detail: "Waiting to join", state: .now),
                              S(title: "Third device", detail: "", state: .next)] && start.stepsDone == 1,
              "setup: this device done, the second under way, the third next")
        let two = start.with(2, "Pixel")
        check(two.steps.map(\.state) == [.done, .done, .now] && two.steps[1].title == "Pixel" && two.stepsDone == 2,
              "setup: a device that joins ticks with its name; the next one is under way")
        check(two.with(3, "iPhone").steps.allSatisfy { $0.state == .done } && two.with(3, "iPhone").stepsDone == 3,
              "setup: all three joined, all done")
        let pair = JoinProgress(joined: [1: "Mac"], devices: 2)
        check(pair.steps.map(\.title) == ["Mac", "Second device"] && pair.steps.count == 2,
              "two-device setup: two steps")

        // Add device: the new device (id 2, the lost one's) is last, and goes by "New device" until it joins.
        let add = JoinProgress(joined: [1: "Mac", 3: "Pixel"], newcomer: 2)
        check(add.steps.map(\.title) == ["Mac", "Pixel", "New device"] && add.steps[2].state == .now
              && add.steps[2].detail == "Waiting to join", "add device: the new device last, named only by its role")
        let joinedNew = add.with(2, "iPhone")
        check(joinedNew.steps[2] == S(title: "iPhone", detail: "Receiving its key pieces", state: .now) && joinedNew.stepsDone == 2,
              "add device: joined but not yet given its key pieces is still under way")
        check(joinedNew.completed().steps[2] == S(title: "iPhone", detail: "Added", state: .done) && joinedNew.completed().stepsDone == 3,
              "add device: done once the key pieces are handed out")
        // The new device while the vault's records arrive; with the key, two steps.
        var receiving = joinedNew
        receiving.received = .init(got: 2, of: 5)
        check(receiving.steps[2].detail == "Receiving the vault, part 2 of 5" && receiving.completed() == joinedNew.completed(),
              "add device: the new device counts the vault's parts, and the count goes when it is done")
        let keyed = JoinProgress(joined: [3: "Pixel", 1: "Mac"], newcomer: 1, devices: 2, members: [1, 3])
        check(keyed.steps.map(\.title) == ["Pixel", "Mac"] && keyed.stepsDone == 1,
              "add device with the key: the host and the new device, no step for a device that never joins")

        // Export emergency key, Rename vault: every device of the vault, by the names it keeps, in id order.
        let run = JoinProgress(devices: 2, members: [1, 3], known: [1: "Mac", 3: "Pixel"]).with(3, "Pixel")
        check(run.steps == [S(title: "Mac", detail: "Waiting to join", state: .now),
                            S(title: "Pixel", detail: "Joined", state: .done)] && run.stepsDone == 1,
              "all-device run: the vault's ids, each named before it joins")
        check(run.allJoined().stepsDone == 2 && run.allJoined().steps[0].title == "Mac",
              "all-device run: once the run goes on, every device is done")

        // The core's steps and the Swift there was: every run of up to three devices.
        var same = true
        for bits in 0..<1024 {
            func ids(_ at: Int) -> Data { Data((1...3).filter { bits >> (at + Int($0) - 1) & 1 == 1 }) }
            for newcomer in [nil, 1, 2, 3] as [UInt8?] {
                let run = JoinRun(joined: ids(0), known: ids(3), newcomer: newcomer, complete: bits >> 9 & 1 == 1, members: ids(6),
                                  devices: UInt8(2 + bits % 2), received: bits % 3 == 0 ? JoinParts(got: 1, of: 4) : nil)
                same = same && joinSteps(run: run) == JoinBefore.steps(run)
            }
        }
        check(same, "the core's steps and the Swift ones")
        let sent = ["1": " Mac\n", "2": "", "3": "Jo's iPhone", "4": "x"]
        check(JoinProgress.parse(sent) == [1: "Mac", 3: "Jo's iPhone"] && deviceNames(sent: sent) == [1: "Mac", 3: "Jo's iPhone"],
              "names sent: ids 1 to 3, trimmed, none empty")
        // Where they differ: an id only as it is written, and a name of so many characters, whatever they are made of.
        check(deviceNames(sent: ["+1": "x", "01": "y"]).isEmpty, "names sent: \"+1\" is no id")
        let long = "e" + String(repeating: "\u{301}", count: 5000)
        check(deviceName(sent: long)?.unicodeScalars.count == 64 && DeviceNames.cleanBefore(long) == long,
              "names sent: one letter with 5,000 accents is cut")
        print("join steps: ok")
    }
}
