declare namespace DATASOPHON {
  interface ServiceInstanceInfo {
    id: number;
    clusterId: number;
    serviceName: string;
    label: string;
    serviceState: string;
    serviceStateCode: number;
    needRestart: boolean;
    frameServiceId: number;
    sortNum: number;
    dashboardUrl?: string;
    alertNum: number;
    catalog: string;
    registeredProgramVersion?: string;
    /** 成功安装或升级的完成时间；DS 升级取验收完成时间。 */
    versionTime?: string | null;
    versionTimeType?: 'INSTALL' | 'UPGRADE' | null;
    latestAvailableVersion?: string;
    upgradeAvailable?: boolean;
    serviceUpgrade?: ServiceUpgradeSummary | null;
    createTime?: string;
    updateTime?: string;
  }

  interface ServiceUpgradeSummary {
    upgradeId: string;
    upgradeMode: string;
    operationKind: string;
    phase: string;
    sourceProgramVersion?: string;
    targetProgramVersion?: string;
    observedSchemaVersion?: string;
    configRestricted: boolean;
    /** 升级记录更新时间，不是健康检测时间。 */
    updateTime?: string;
  }

  interface RolePort {
    paramName: string;
    label: string;
    port: number;
  }

  /** 旧响应缺少观测字段，未巡检的角色也可能返回 null。 */
  interface RoleObservation {
    serviceRoleStateCode?: number;
    lastProbeStatus?: 'RUNNING' | 'STOPPED' | 'UNKNOWN' | null;
    probeValid?: boolean | null;
    lastProbeReason?: string | null;
    /** 登记状态可被命令或告警单独更新，此时间只属于上次有效探测。 */
    lastReliableTime?: string | null;
    observationSeq?: number | null;
  }

  interface ServiceRoleInstanceInfo extends RoleObservation {
    id: number;
    serviceId: number;
    serviceRoleName: string;
    hostname: string;
    roleGroupId: number;
    roleGroupName?: string;
    serviceRoleState: string;
    serviceRoleStateCode: number;
    clusterId: number;
    createTime?: string;
    /** 该角色实例当前监听的端口(可能多个),查不到时为空数组或未定义。 */
    ports?: RolePort[];
  }

  interface WebuiInfo {
    name: string;
    webUrl: string;
  }

  /**
   * 服务配置参数项，对应后端 ServiceConfig 模型。
   * type 决定前端渲染控件类型：
   *   input / password / slider / switch / select / multipleSelect /
   *   multiple / multipleWithKey / multipleWithMap
   */
  interface ConfigField {
    name: string;
    label: string;
    value: any;
    defaultValue?: any;
    description?: string;
    required: boolean;
    enabled: boolean;
    hidden?: boolean;
    /** 是否允许运维录入。hidden 且非 configurableInWizard 的项由平台托管，前端一律不渲染 */
    configurableInWizard?: boolean;
    type: string;
    configType?: string;
    minValue?: number;
    maxValue?: number;
    unit?: string;
    selectValue?: string[];
    key?: string;
    originalName?: string;
    separator?: string;
  }
}
