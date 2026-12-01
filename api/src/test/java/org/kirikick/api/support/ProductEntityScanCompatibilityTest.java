package org.kirikick.api.support;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.persistence.EntityManagerFactory;
import java.util.Arrays;
import java.util.LinkedHashSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.kirikick.api.ApiApplication;
import org.kirikick.api.roommembership.domain.RoomMembership;
import org.kirikick.api.roommembership.repository.RoomMembershipRepository;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.boot.autoconfigure.AutoConfigurationPackages;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.data.jpa.JpaRepositoriesAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.domain.EntityScanPackages;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.annotation.AnnotatedElementUtils;

class ProductEntityScanCompatibilityTest {

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "org.kirikick.api.publication.phase1.OpenRoomHttpPostgresTest$DomainEntities",
        "org.kirikick.api.publication.phase1.OpenRoomHttpSecurityPostgresTest$DomainEntities",
        "org.kirikick.api.publication.phase1.OpenRoomHttpConcurrencyPostgresTest$DomainEntities",
        "org.kirikick.api.support.PostgresInstantTimeZoneTest"
      })
  @DisplayName("최신 스키마 테스트의 엔티티 범위는 제품 저장소 전체를 등록할 수 있다")
  void registersProductRepositoriesWithTheActualEntityScan(String configurationName)
      throws ClassNotFoundException {
    EntityScan scan =
        AnnotatedElementUtils.findMergedAnnotation(
            Class.forName(configurationName, false, getClass().getClassLoader()), EntityScan.class);
    assertThat(scan).isNotNull();
    var packages = new LinkedHashSet<String>();
    packages.addAll(Arrays.asList(scan.basePackages()));
    Arrays.stream(scan.basePackageClasses()).map(Class::getPackageName).forEach(packages::add);

    // Use the real scan declaration without starting its PostgreSQL/Redis test infrastructure.
    new ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                DataSourceAutoConfiguration.class,
                HibernateJpaAutoConfiguration.class,
                JpaRepositoriesAutoConfiguration.class))
        .withInitializer(context -> {
          var registry = (BeanDefinitionRegistry) context.getBeanFactory();
          AutoConfigurationPackages.register(registry, ApiApplication.class.getPackageName());
          EntityScanPackages.register(registry, packages);
        })
        .withPropertyValues(
            "spring.datasource.url=jdbc:h2:mem:entity_scan_compatibility;DB_CLOSE_DELAY=-1",
            "spring.datasource.driver-class-name=org.h2.Driver",
            "spring.jpa.hibernate.ddl-auto=create-drop")
        .run(context -> {
          assertThat(context).hasNotFailed().hasSingleBean(RoomMembershipRepository.class);
          assertThat(
                  context
                      .getBean(EntityManagerFactory.class)
                      .getMetamodel()
                      .managedType(RoomMembership.class)
                      .getJavaType())
              .isEqualTo(RoomMembership.class);
        });
  }
}
