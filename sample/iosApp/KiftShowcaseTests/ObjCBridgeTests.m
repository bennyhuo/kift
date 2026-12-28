#import <XCTest/XCTest.h>
#import "ObjCSnapshotFormatter.h"

@interface ObjCBridgeTests : XCTestCase
@end

@implementation ObjCBridgeTests

- (void)testObjCFormatterCallsKotlin {
    NSString *summary = [ObjCSnapshotFormatter formatDefaultKotlinSummary];
    XCTAssertNotNil(summary);
    XCTAssertTrue([summary containsString:@"Kift Showcase"]);
    XCTAssertTrue([summary containsString:@"5/5 verified"]);
}

@end
