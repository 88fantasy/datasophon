declare namespace DATASOPHON {
  interface DsUpgradeStatus {
    upgradeId: string;
    clusterId: number;
    serviceInstanceId: number;
    operationKind: string;
    phase: string;
    sourceProgramVersion?: string;
    targetProgramVersion?: string;
    observedSchemaVersion?: string;
    lastError?: string;
    acceptedBy?: string;
    acceptedTime?: string;
  }
}
