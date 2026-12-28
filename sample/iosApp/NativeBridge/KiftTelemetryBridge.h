#import <Foundation/Foundation.h>
#include <stdint.h>

NS_ASSUME_NONNULL_BEGIN

int64_t kift_monotonic_millis(void);

@protocol KiftTelemetryObserver <NSObject>
- (void)telemetryBridgeDidRecordEvent:(NSString *)eventName durationMs:(int64_t)durationMs;
@end

@interface KiftTelemetryBridge : NSObject

@property (nonatomic, weak, nullable) id<KiftTelemetryObserver> observer;
@property (nonatomic, readonly) NSInteger checkpointCount;

+ (instancetype)sharedBridge;
- (void)recordCheckpointWithLabel:(NSString *)label timestampMs:(int64_t)timestampMs;

@end

NS_ASSUME_NONNULL_END
