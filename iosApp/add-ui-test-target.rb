require 'xcodeproj'

project_path = File.expand_path('iosApp/iosApp.xcodeproj', Dir.pwd)
project = Xcodeproj::Project.open(project_path)

app_target = project.targets.find { |t| t.name == 'iosApp' } or abort('iosApp target not found')
app_config = app_target.build_configurations.first

# Team and bundle id live in Config.xcconfig, not in the target's build settings.
xcconfig_path = File.expand_path('iosApp/Configuration/Config.xcconfig', Dir.pwd)
xcconfig = Xcodeproj::Config.new(xcconfig_path)
team_id = xcconfig.attributes['TEAM_ID'] or abort('TEAM_ID missing from Config.xcconfig')
app_bundle_id = xcconfig.attributes['PRODUCT_BUNDLE_IDENTIFIER'] or abort('PRODUCT_BUNDLE_IDENTIFIER missing')

test_target = project.targets.find { |t| t.name == 'iosAppUITests' }
unless test_target
  test_target = project.new_target(:ui_test_bundle, 'iosAppUITests', :ios, '18.0')
  test_target.add_dependency(app_target)
end

group = project.main_group.find_subpath('iosAppUITests', true)
group.path = 'iosAppUITests'
group.source_tree = '<group>'
file_ref = group.files.find { |f| f.path == 'iosAppUITests.swift' } || group.new_file('iosAppUITests.swift')
unless test_target.source_build_phase.files_references.include?(file_ref)
  test_target.source_build_phase.add_file_reference(file_ref)
end

test_target.build_configurations.each do |config|
  # Inherit the app's xcconfig so $(TEAM_ID) and the rest resolve exactly as they do for the app.
  config.base_configuration_reference = app_config.base_configuration_reference
  # The xcconfig sets PRODUCT_NAME=Giza, which this target would inherit and collide with the
  # app's Swift module. Name it for itself.
  config.build_settings['PRODUCT_NAME'] = 'iosAppUITests'
  config.build_settings['PRODUCT_MODULE_NAME'] = 'iosAppUITests'
  config.build_settings['TEST_TARGET_NAME'] = 'iosApp'
  config.build_settings['DEVELOPMENT_TEAM'] = '$(TEAM_ID)'
  config.build_settings['PRODUCT_BUNDLE_IDENTIFIER'] = "#{app_bundle_id}.uitests"
  config.build_settings['CODE_SIGN_STYLE'] = 'Automatic'
  config.build_settings['SWIFT_VERSION'] = '5.0'
  config.build_settings['IPHONEOS_DEPLOYMENT_TARGET'] = '18.0'
  config.build_settings['GENERATE_INFOPLIST_FILE'] = 'YES'
end

# Foundation/XCTest autolink; an explicit SDK-pinned framework reference only dangles on
# other Xcode installs.
test_target.frameworks_build_phase.files.to_a.each do |build_file|
  build_file.remove_from_project if build_file.display_name.include?('Foundation')
end
project.files.to_a.each do |file|
  file.remove_from_project if file.path.to_s.include?('Foundation.framework')
end

project.save

# A shared scheme so `xcodebuild test -scheme iosAppUITests` works.
scheme_path = File.join(project_path, 'xcshareddata', 'xcschemes', 'iosAppUITests.xcscheme')
unless File.exist?(scheme_path)
  scheme = Xcodeproj::XCScheme.new
  scheme.add_build_target(app_target)
  scheme.add_test_target(test_target)
  scheme.set_launch_target(app_target)
  scheme.save_as(project_path, 'iosAppUITests', true)
end
puts "iosAppUITests ready (team #{team_id}, bundle #{app_bundle_id}.uitests)"
