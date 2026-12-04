import additionalMonitor from './zh-CN/additionalMonitor';
import apisixGateway from './zh-CN/apisixGateway';
import apisixMonitor from './zh-CN/apisixMonitor';
import clusterDashboard from './zh-CN/clusterDashboard';
import component from './zh-CN/component';
import dolphinSchedulerMonitor from './zh-CN/dolphinSchedulerMonitor';
import dorisActiveTask from './zh-CN/dorisActiveTask';
import dorisMonitor from './zh-CN/dorisMonitor';
import dsWorkflow from './zh-CN/dsWorkflow';
import globalHeader from './zh-CN/globalHeader';
import gravitinoMonitor from './zh-CN/gravitinoMonitor';
import juicefsMonitor from './zh-CN/juicefsMonitor';
import lineage from './zh-CN/lineage';
import menu from './zh-CN/menu';
import nacosMonitor from './zh-CN/nacosMonitor';
import network from './zh-CN/network';
import nginxMonitor from './zh-CN/nginxMonitor';
import pages from './zh-CN/pages';
import prometheusMonitor from './zh-CN/prometheusMonitor';
import rustfsMonitor from './zh-CN/rustfsMonitor';
import seaTunnel from './zh-CN/seaTunnel';
import settingDrawer from './zh-CN/settingDrawer';
import settings from './zh-CN/settings';
import valkeyMonitor from './zh-CN/valkeyMonitor';
import zookeeperMonitor from './zh-CN/zookeeperMonitor';

import serviceUpgrade from './zh-CN/serviceUpgrade';

export default {
  ...serviceUpgrade,
  'navBar.lang': '语言',
  'layout.user.link.help': '帮助',
  'layout.user.link.privacy': '隐私',
  'layout.user.link.terms': '条款',
  'app.preview.down.block': '下载此页面到本地项目',
  ...pages,
  ...globalHeader,
  ...menu,
  ...settingDrawer,
  ...settings,
  ...network,
  ...component,
  ...prometheusMonitor,
  ...zookeeperMonitor,
  ...dolphinSchedulerMonitor,
  ...dsWorkflow,
  ...dorisMonitor,
  ...dorisActiveTask,
  ...nacosMonitor,
  ...gravitinoMonitor,
  ...nginxMonitor,
  ...valkeyMonitor,
  ...apisixMonitor,
  ...rustfsMonitor,
  ...seaTunnel,
  ...juicefsMonitor,
  ...additionalMonitor,
  ...clusterDashboard,
  ...lineage,
  ...apisixGateway,
};
