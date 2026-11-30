#!/bin/sh
#

rm -rf mavendb-loader/dist/

./mvnw clean package test install -e || exit 1
# Maven site of all modules, with the javadoc of all modules at target/staging/apidocs
# and the dependency graph (depgraph-maven-plugin) at target/staging/apidocs/dependency-graph.svg
./mvnw site site:stage

# 3rd party dependencies. Updates only of the dependencies declared here, not of the hundreds of libraries the imported
# spring-boot-dependencies BOM manages: those move together with spring-boot.version
./mvnw dependency:copy-dependencies dependency:tree versions:display-dependency-updates -DprocessDependencyManagementTransitive=false

cd mavendb-loader/dist && unzip *.zip
