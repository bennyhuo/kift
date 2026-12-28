#import "ObjCSnapshotFormatter.h"
#import <KiftShared/KiftShared.h>

@implementation ObjCSnapshotFormatter

+ (NSString *)formatDefaultKotlinSummary {
    KiftSharedDiagnosticSnapshot *snapshot = [KiftSharedShowcaseEngineKt createDefaultSnapshot];
    return [KiftSharedShowcaseEngineKt formatSummarySnapshot:snapshot];
}

@end
