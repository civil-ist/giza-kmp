import XCTest

final class iosAppUITests: XCTestCase {
    override func setUpWithError() throws {
        continueAfterFailure = false
    }

    func testAppLaunchesAndRenders() throws {
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.wait(for: .runningForeground, timeout: 60), "app did not reach the foreground")
        XCTAssertGreaterThan(app.descendants(matching: .any).count, 0, "app rendered no UI elements")
    }
}
