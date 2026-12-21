package com.ultimate00s.aiops.agent.cloud;

import com.ultimate00s.aiops.config.AiopsProperties;
import java.util.List;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingGroup;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.DeploymentRolloutState;
import software.amazon.awssdk.services.ecs.model.Service;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;

// 자격증명은 SDK 기본 체인 (환경변수 · 인스턴스 · 태스크 역할) 을 쓴다. 클라이언트 생성은 AWS 를 호출하지 않는다.
@Component
class AwsCloudGateway implements CloudGateway, AutoCloseable {

    private final EcsClient ecs;
    private final AutoScalingClient autoScaling;
    private final Ec2Client ec2;
    private final ElasticLoadBalancingV2Client elb;

    AwsCloudGateway(AiopsProperties props) {
        Region region = Region.of(props.region());
        this.ecs = EcsClient.builder().region(region).build();
        this.autoScaling = AutoScalingClient.builder().region(region).build();
        this.ec2 = Ec2Client.builder().region(region).build();
        this.elb = ElasticLoadBalancingV2Client.builder().region(region).build();
    }

    @Override
    public EcsService describeEcsService(String cluster, String service) {
        var res = ecs.describeServices(r -> r.cluster(cluster).services(service));
        if (res.services().isEmpty()) {
            throw new IllegalStateException("ECS 서비스를 찾지 못했습니다: " + res.failures());
        }
        Service s = res.services().get(0);
        boolean inProgress = s.deployments().size() > 1
                || s.deployments().stream().anyMatch(d -> d.rolloutState() == DeploymentRolloutState.IN_PROGRESS);
        return new EcsService(s.desiredCount(), s.runningCount(), s.pendingCount(), s.deployments().size(),
                inProgress);
    }

    @Override
    public List<String> listServiceTasks(String cluster, String service) {
        return ecs.listTasksPaginator(r -> r.cluster(cluster).serviceName(service)).taskArns().stream().toList();
    }

    @Override
    public AsgState describeAsg(String name) {
        List<AutoScalingGroup> groups = autoScaling.describeAutoScalingGroups(r -> r.autoScalingGroupNames(name))
                .autoScalingGroups();
        if (groups.isEmpty()) {
            throw new IllegalStateException("ASG 를 찾지 못했습니다: " + name);
        }
        AutoScalingGroup g = groups.get(0);
        return new AsgState(g.autoScalingGroupName(), g.minSize(), g.maxSize(), g.desiredCapacity(),
                g.instances().stream()
                        .map(i -> new AsgInstance(i.instanceId(), i.lifecycleStateAsString(), i.healthStatus()))
                        .toList());
    }

    @Override
    public List<TargetHealth> describeTargetHealth(String targetGroupArn) {
        return elb.describeTargetHealth(r -> r.targetGroupArn(targetGroupArn)).targetHealthDescriptions().stream()
                .map(d -> new TargetHealth(d.target().id(), d.target().port(), d.targetHealth().stateAsString(),
                        d.targetHealth().reasonAsString()))
                .toList();
    }

    @Override
    public void updateDesiredCount(String cluster, String service, int desiredCount) {
        ecs.updateService(r -> r.cluster(cluster).service(service).desiredCount(desiredCount));
    }

    @Override
    public void stopTask(String cluster, String taskArn, String reason) {
        ecs.stopTask(r -> r.cluster(cluster).task(taskArn).reason(reason));
    }

    @Override
    public void setDesiredCapacity(String asgName, int desiredCapacity) {
        autoScaling.setDesiredCapacity(r -> r.autoScalingGroupName(asgName).desiredCapacity(desiredCapacity));
    }

    @Override
    public void rebootInstance(String instanceId) {
        ec2.rebootInstances(r -> r.instanceIds(instanceId));
    }

    @Override
    public void close() {
        ecs.close();
        autoScaling.close();
        ec2.close();
        elb.close();
    }
}
