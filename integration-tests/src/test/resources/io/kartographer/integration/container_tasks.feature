@smoke @integration
Feature: Container Tasks
  Verify that ContainerBuild and ContainerPush build the correct Docker/Nerdctl commands.

  Scenario: Build a container image using Docker
    Given we load container script "examples/container/karto.kts"
    When we dry-run the ContainerBuild task "docker-build"
    Then the executed container command should be "docker build -t my-app -f Dockerfile ."

  Scenario: Push a container image using Docker
    Given we load container script "examples/container/karto.kts"
    When we dry-run the ContainerBuild task "docker-build-versioned"
    And we dry-run the ContainerPush task "docker-push"
    Then the executed container commands should be:
      | docker build -t my-app:1.0 -f Dockerfile --build-arg VERSION=1.0 . |
      | docker tag my-app:1.0 my-reg.com/my-app:1.0 |
      | docker push my-reg.com/my-app:1.0           |

  Scenario: Build a container image with platform, version and rootful client
    Given we load container script "examples/container/karto.kts"
    When we dry-run the ContainerBuild task "container-build-full"
    Then the executed container command should be "sudo env GOMEMLIMIT=1GiB nerdctl build -t my-app:2.0.0 -f Dockerfile --build-arg VERSION=2.0.0 --platform linux/amd64 --output=type=image,unpack=true ."
    And the task "container-build-full" should require elevation
    And the task "docker-build" should not require elevation

  Scenario: Push a container image with rootful client
    Given we load container script "examples/container/karto.kts"
    When we dry-run the ContainerPush task "container-push-rootful"
    Then the executed container commands should be:
      | sudo nerdctl tag my-app:1.0 my-reg.com/my-app:1.0 |
      | sudo nerdctl push --all-platforms my-reg.com/my-app:1.0 |
    And the task "container-push-rootful" should require elevation
    And the task "docker-push" should not require elevation

  Scenario: Push a container image failure during tagging
    Given we load container script "examples/container/karto.kts"
    And we configure execution environment to fail on next commands
    When we dry-run the ContainerBuild task "docker-build-versioned"
    And we dry-run the ContainerPush task "docker-push" and expect failure
    Then the execution result should be failure

  Scenario: A container matrix shares one capped build resource and wires pushes to builds
    Given we load container script "examples/container/karto.kts"
    Then the container task "matrix/build/alpha" should acquire the "container-build" semaphore with 2 permits
    And the container task "matrix/build/beta" should acquire the "container-build" semaphore with 2 permits
    And the container task "matrix/push/alpha" should acquire no semaphores
    And the container task "matrix/push/alpha" should depend on "matrix/build/alpha"
    And the container task "matrix/push/beta" should depend on "matrix/build/beta"
    And the container push "matrix/push/beta" should read the build invocation "matrix/build/beta"

  Scenario: Running the push group builds each image exactly once
    Given we load container script "examples/container/karto.kts"
    When we execute the container group "matrix/push"
    Then the execution result should succeed
    And exactly 2 container build commands should have run
    And exactly 2 container push commands should have run
    And the container command containing "build -t registry.example.com/team/alpha" should run before the command containing "build -t registry.example.com/team/beta"
    And the container command containing "build -t registry.example.com/team/beta" should run before the command containing "push --all-platforms registry.example.com/team/beta"
    And every container build command should contain:
      | sudo env GOMEMLIMIT=1GiB        |
      | --namespace k8s.io             |
      | --output=type=image,unpack=true |
