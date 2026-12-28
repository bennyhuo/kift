#import "KiftTelemetryBridge.h"
#import <mach/mach_time.h>

int64_t kift_monotonic_millis(void) {
    static mach_timebase_info_data_t timebase;
    if (timebase.denom == 0) {
        mach_timebase_info(&timebase);
    }
    uint64_t now = mach_absolute_time();
    uint64_t nanos = (now * timebase.numer) / timebase.denom;
    return (int64_t)(nanos / 1000000ULL);
}

@interface KiftTelemetryBridge ()
@property (nonatomic, readwrite) NSInteger checkpointCount;
@end

@implementation KiftTelemetryBridge

+ (instancetype)sharedBridge {
    static KiftTelemetryBridge *instance = nil;
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        instance = [[self alloc] init];
    });
    return instance;
}

- (void)recordCheckpointWithLabel:(NSString *)label timestampMs:(int64_t)timestampMs {
    self.checkpointCount += 1;
    NSLog(@"[I] <KiftTelemetryBridge.m:31::recordCheckpoint> checkpoint=%@ ts=%lld count=%ld",
          label, timestampMs, (long)self.checkpointCount);
    [self.observer telemetryBridgeDidRecordEvent:label durationMs:(timestampMs % 1000)];
}

@end
